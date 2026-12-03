package com.example.naverauto;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 캡처한 화면을 폰의 공용 갤러리(Pictures/NaverAuto)에 저장한다.
 *
 *   Android 10(API 29) 이상 → MediaStore (저장소 권한 불필요, RELATIVE_PATH 사용)
 *   Android 8.0~9(API 26~28) → 공용 Pictures 폴더에 직접 쓰고 MediaScannerConnection 으로 알림
 *                              (WRITE_EXTERNAL_STORAGE 런타임 권한 필요)
 *
 * 앱 전용 캡처 폴더(RelayProjection.captureDir)의 파일은 서버 업로드 후 지워지므로,
 * 갤러리에 남기려면 업로드 전에 이 클래스로 한 부 더 저장한다.
 */
public final class RelayGallery {

    /** 갤러리 안의 앨범(폴더) 이름 → Pictures/NaverAuto */
    public static final String ALBUM = "NaverAuto";

    private static final int BUFFER_SIZE = 64 * 1024;

    private RelayGallery() {
    }

    /** 저장 결과. error 가 null 이면 성공. */
    public static final class Result {
        /** 사람이 읽는 경로: Pictures/NaverAuto/NaverAuto_20261203_201730_123.jpg */
        public final String path;
        /** MediaStore content:// (8.0~9 는 file:// ) */
        public final String uri;
        public final String error;

        private Result(String path, String uri, String error) {
            this.path = path;
            this.uri = uri;
            this.error = error;
        }
    }

    /** 이 기기에서 갤러리 저장이 가능한지(8.0~9 는 저장소 권한까지 확인). */
    public static boolean isAvailable(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return true;
        }
        return hasLegacyWritePermission(context);
    }

    /** Android 8.0~9 에서 필요한 WRITE_EXTERNAL_STORAGE 권한 보유 여부. */
    public static boolean hasLegacyWritePermission(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return true;
        }
        try {
            return context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 원본 캡처 파일을 갤러리에 한 부 저장한다. */
    public static Result save(Context context, File source) {
        if (context == null || source == null || !source.exists()) {
            return new Result(null, null, "저장할 캡처 파일이 없습니다.");
        }
        String name = buildFileName(source);
        String mime = mimeType(name);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return saveWithMediaStore(context, source, name, mime);
        }
        return saveToPublicPictures(context, source, name, mime);
    }

    // ------------------------------------------------------------ 갤러리 비우기
    /** clear_gallery 결과. */
    public static final class ClearResult {
        /** 지운 캡처(항목) 수 */
        public final int removed;
        public final String error;

        private ClearResult(int removed, String error) {
            this.removed = removed;
            this.error = error;
        }
    }

    /**
     * Pictures/NaverAuto 안의 캡처를 모두 지운다(새 이벤트 캡처가 갤러리 맨 앞에 오도록).
     * 앨범 폴더 자체는 남고, 사용자가 직접 넣은 다른 사진은 건드리지 않는다.
     */
    public static ClearResult clear(Context context) {
        if (context == null) {
            return new ClearResult(0, "앱 컨텍스트가 없습니다.");
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return clearWithMediaStore(context);
        }
        return clearPublicPictures(context);
    }

    private static ClearResult clearWithMediaStore(Context context) {
        ContentResolver resolver = context.getContentResolver();
        Uri collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String selection = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?";
        String[] args = new String[]{Environment.DIRECTORY_PICTURES + "/" + ALBUM + "%"};
        List<Long> ids = new ArrayList<Long>();
        Cursor cursor = null;
        try {
            cursor = resolver.query(collection, new String[]{MediaStore.MediaColumns._ID},
                    selection, args, null);
            if (cursor != null) {
                while (cursor.moveToNext()) {
                    ids.add(cursor.getLong(0));
                }
            }
        } catch (Throwable t) {
            return new ClearResult(0, "갤러리 목록을 읽지 못했습니다: " + describe(t));
        } finally {
            closeQuietly(cursor);
        }

        int removed = 0;
        String error = null;
        for (Long id : ids) {
            try {
                if (resolver.delete(ContentUris.withAppendedId(collection, id), null, null) > 0) {
                    removed++;
                }
            } catch (Throwable t) {
                // 다른 앱이 만든 항목 등 지울 수 없는 것은 건너뛴다.
                error = describe(t);
            }
        }
        if (removed == 0 && error != null) {
            return new ClearResult(0, "갤러리 캡처를 지우지 못했습니다: " + error);
        }
        return new ClearResult(removed, null);
    }

    @SuppressWarnings("deprecation")
    private static ClearResult clearPublicPictures(Context context) {
        if (!hasLegacyWritePermission(context)) {
            return new ClearResult(0,
                    "저장소 권한이 없습니다. 앱 첫 화면의 「저장소 권한 허용」을 눌러 주세요.");
        }
        try {
            File dir = new File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    ALBUM);
            File[] files = dir.listFiles();
            if (files == null || files.length == 0) {
                return new ClearResult(0, null);
            }
            int removed = 0;
            List<String> paths = new ArrayList<String>();
            for (File file : files) {
                if (file == null || !file.isFile()) {
                    continue;
                }
                String name = file.getName();
                if (!name.startsWith("NaverAuto_")) {
                    continue;   // 이 앱이 만든 캡처만 지운다
                }
                String path = file.getAbsolutePath();
                if (file.delete()) {
                    removed++;
                    paths.add(path);
                }
            }
            if (!paths.isEmpty()) {
                try {
                    // 지운 파일을 미디어 목록에서도 빼도록 스캔을 갱신한다.
                    MediaScannerConnection.scanFile(context,
                            paths.toArray(new String[0]), null, null);
                } catch (Throwable ignored) {
                }
            }
            return new ClearResult(removed, null);
        } catch (Throwable t) {
            return new ClearResult(0, "갤러리 캡처를 지우지 못했습니다: " + describe(t));
        }
    }

    // ------------------------------------------------------------ Android 10+
    private static Result saveWithMediaStore(Context context, File source, String name, String mime) {
        ContentResolver resolver = context.getContentResolver();
        String relativeDir = Environment.DIRECTORY_PICTURES + "/" + ALBUM;
        Uri uri = null;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Images.Media.MIME_TYPE, mime);
            values.put(MediaStore.Images.Media.RELATIVE_PATH, relativeDir);
            values.put(MediaStore.Images.Media.DATE_ADDED, System.currentTimeMillis() / 1000L);
            values.put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis());
            values.put(MediaStore.Images.Media.IS_PENDING, 1);

            uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                return new Result(null, null, "갤러리에 항목을 만들지 못했습니다(MediaStore insert 실패).");
            }

            OutputStream out = resolver.openOutputStream(uri, "w");
            if (out == null) {
                safeDelete(resolver, uri);
                return new Result(null, null, "갤러리 파일을 열지 못했습니다(MediaStore openOutputStream 실패).");
            }
            try {
                if (!copy(source, out)) {
                    safeDelete(resolver, uri);
                    return new Result(null, null, "갤러리 파일 쓰기에 실패했습니다.");
                }
            } finally {
                closeQuietly(out);
            }

            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(uri, done, null, null);

            return new Result(relativeDir + "/" + name, uri.toString(), null);
        } catch (Throwable t) {
            if (uri != null) {
                safeDelete(resolver, uri);
            }
            return new Result(null, null, "갤러리 저장 실패: " + describe(t));
        }
    }

    private static void safeDelete(ContentResolver resolver, Uri uri) {
        try {
            resolver.delete(uri, null, null);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------ Android 8.0~9
    @SuppressWarnings("deprecation")
    private static Result saveToPublicPictures(Context context, File source, String name, String mime) {
        if (!hasLegacyWritePermission(context)) {
            return new Result(null, null,
                    "저장소 권한이 없습니다. 앱 첫 화면의 「저장소 권한 허용」을 눌러 주세요.");
        }
        try {
            File dir = new File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    ALBUM);
            if (!dir.exists() && !dir.mkdirs()) {
                return new Result(null, null, "갤러리 폴더를 만들지 못했습니다: " + dir.getAbsolutePath());
            }
            File dest = new File(dir, name);
            FileOutputStream out = new FileOutputStream(dest);
            try {
                if (!copy(source, out)) {
                    closeQuietly(out);
                    //noinspection ResultOfMethodCallIgnored
                    dest.delete();
                    return new Result(null, null, "갤러리 파일 쓰기에 실패했습니다.");
                }
                out.flush();
            } finally {
                closeQuietly(out);
            }
            try {
                MediaScannerConnection.scanFile(context,
                        new String[]{dest.getAbsolutePath()}, new String[]{mime}, null);
            } catch (Throwable ignored) {
                // 스캔 실패해도 파일은 남는다 — 갤러리 앱이 새로고침 때 집어 간다.
            }
            return new Result(Environment.DIRECTORY_PICTURES + "/" + ALBUM + "/" + name,
                    Uri.fromFile(dest).toString(), null);
        } catch (Throwable t) {
            return new Result(null, null, "갤러리 저장 실패: " + describe(t));
        }
    }

    // ------------------------------------------------------------ 공통
    private static String buildFileName(File source) {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
        String ext = extensionOf(source.getName());
        return "NaverAuto_" + stamp + "." + ext;
    }

    private static String extensionOf(String fileName) {
        if (fileName == null) {
            return "jpg";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "jpg";
        }
        String ext = fileName.substring(dot + 1).toLowerCase(Locale.US);
        if ("png".equals(ext) || "jpg".equals(ext) || "jpeg".equals(ext) || "webp".equals(ext)) {
            return "jpeg".equals(ext) ? "jpg" : ext;
        }
        return "jpg";
    }

    private static String mimeType(String fileName) {
        String ext = extensionOf(fileName);
        if ("png".equals(ext)) {
            return "image/png";
        }
        if ("webp".equals(ext)) {
            return "image/webp";
        }
        return "image/jpeg";
    }

    private static boolean copy(File source, OutputStream out) {
        InputStream in = null;
        try {
            in = new FileInputStream(source);
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            boolean any = false;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                any = true;
            }
            return any;
        } catch (Throwable t) {
            return false;
        } finally {
            closeQuietly(in);
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Throwable ignored) {
        }
    }

    private static String describe(Throwable t) {
        String m = t.getMessage();
        return (m == null || m.trim().isEmpty()) ? t.getClass().getSimpleName() : m;
    }
}
