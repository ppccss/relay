package com.example.naverauto;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;

/**
 * Android 8.0~10(API 26~29) 화면 캡처 담당.
 *
 * Android 11(API 30) 이상은 접근성 서비스의 takeScreenshot() 을 쓰므로 이 클래스는 쓰지 않습니다.
 * 8.0~10 에는 그 API 가 없어서, 사용자가 한 번 허용한 MediaProjection 으로
 * VirtualDisplay + ImageReader 를 만들어 화면을 JPEG 로 저장합니다.
 *
 * 권한 허용 결과(resultCode, data)는 MainActivity 가 받아
 * RelayPollerService(포그라운드 서비스)로 넘기고, 여기서 MediaProjection 을 붙잡고 있습니다.
 */
public final class RelayProjection {

    /** 상태(권한·해상도) 보호용 — 짧게만 잡습니다(화면 그리기 스레드를 막지 않도록). */
    private static final Object LOCK = new Object();
    /** 캡처 한 번을 직렬화하는 잠금 — 캡처가 도는 동안에도 상태 조회는 됩니다. */
    private static final Object CAPTURE_LOCK = new Object();
    private static final int MAX_CAPTURE_WIDTH = 1080;

    private static MediaProjection projection;
    private static VirtualDisplay virtualDisplay;
    private static ImageReader imageReader;
    private static int width;
    private static int height;
    private static int densityDpi;

    private RelayProjection() {
    }

    /** 권한 허용 결과로 MediaProjection 을 붙잡는다. 성공하면 true. */
    public static boolean attach(Context context, int resultCode, Intent data) {
        if (context == null || data == null || resultCode != Activity.RESULT_OK) {
            return false;
        }
        MediaProjectionManager manager =
                (MediaProjectionManager) context.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (manager == null) {
            return false;
        }
        MediaProjection created;
        try {
            created = manager.getMediaProjection(resultCode, data);
        } catch (Throwable t) {
            created = null;
        }
        if (created == null) {
            return false;
        }
        synchronized (CAPTURE_LOCK) {
            releaseLocked();
            synchronized (LOCK) {
                projection = created;
                measureLocked(context);
            }
        }
        try {
            created.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    release();
                }
            }, new Handler(Looper.getMainLooper()));
        } catch (Throwable ignored) {
        }
        return true;
    }

    public static boolean isReady() {
        synchronized (LOCK) {
            return projection != null;
        }
    }

    /** 설정·상태 화면에 보여 줄 짧은 설명. */
    public static String describe() {
        synchronized (LOCK) {
            if (projection == null) {
                return "화면 캡처 권한 없음";
            }
            return "화면 캡처 권한 있음 (" + width + "x" + height + ")";
        }
    }

    public static void release() {
        synchronized (CAPTURE_LOCK) {
            releaseLocked();
        }
    }

    /**
     * 지금 화면을 찍어 JPEG 파일로 저장한다. 실패하면 null.
     * 반드시 백그라운드 스레드에서 호출하세요.
     */
    public static File capture(Context context, long timeoutMs) {
        if (context == null) {
            return null;
        }
        if (!isReady()) {
            return null;
        }
        synchronized (CAPTURE_LOCK) {
            Image image = null;
            byte[] jpeg;
            try {
                if (!ensureDisplay()) {
                    return null;
                }
                // 첫 프레임은 검은 화면일 수 있어 조금 기다린 뒤 최신 프레임을 쓴다.
                drain();
                sleep(350);
                drain();

                long deadline = System.currentTimeMillis() + Math.max(1000, timeoutMs);
                while (System.currentTimeMillis() < deadline) {
                    image = acquire();
                    if (image != null) {
                        break;
                    }
                    sleep(80);
                }
                if (image == null) {
                    return null;
                }
                jpeg = toJpeg(image);
            } catch (Throwable t) {
                return null;
            } finally {
                if (image != null) {
                    try {
                        image.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (jpeg == null || jpeg.length == 0) {
                return null;
            }
            return saveFile(context, jpeg);
        }
    }

    // ------------------------------------------------------------ 내부
    private static void measureLocked(Context context) {
        try {
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            Display display = wm == null ? null : wm.getDefaultDisplay();
            if (display == null) {
                width = 0;
                height = 0;
                densityDpi = 320;
                return;
            }
            DisplayMetrics metrics = new DisplayMetrics();
            display.getRealMetrics(metrics);
            int realW = metrics.widthPixels;
            int realH = metrics.heightPixels;
            if (realW <= 0 || realH <= 0) {
                width = 0;
                height = 0;
                densityDpi = 320;
                return;
            }
            float scale = realW > MAX_CAPTURE_WIDTH ? (MAX_CAPTURE_WIDTH / (float) realW) : 1f;
            width = Math.round(realW * scale);
            height = Math.round(realH * scale);
            densityDpi = Math.max(120, Math.round(metrics.densityDpi * scale));
        } catch (Throwable t) {
            width = 0;
            height = 0;
            densityDpi = 320;
        }
    }

    private static boolean ensureDisplay() {
        synchronized (LOCK) {
            if (projection == null) {
                return false;
            }
            if (virtualDisplay != null && imageReader != null) {
                return true;
            }
            if (width <= 0 || height <= 0) {
                return false;
            }
            try {
                imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
                virtualDisplay = projection.createVirtualDisplay(
                        "relay-capture",
                        width,
                        height,
                        densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        imageReader.getSurface(),
                        null,
                        null);
            } catch (Throwable t) {
                releaseDisplayLocked();
                return false;
            }
            if (virtualDisplay == null || imageReader == null) {
                releaseDisplayLocked();
                return false;
            }
            return true;
        }
    }

    private static Image acquire() {
        synchronized (LOCK) {
            if (imageReader == null) {
                return null;
            }
            try {
                return imageReader.acquireLatestImage();
            } catch (Throwable t) {
                return null;
            }
        }
    }

    private static void drain() {
        for (int i = 0; i < 4; i++) {
            Image stale = acquire();
            if (stale == null) {
                return;
            }
            try {
                stale.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static byte[] toJpeg(Image image) {
        int imageWidth = image.getWidth();
        int imageHeight = image.getHeight();
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        int rowPadding = rowStride - pixelStride * imageWidth;
        int paddedWidth = imageWidth + (pixelStride > 0 ? rowPadding / pixelStride : 0);

        Bitmap padded;
        try {
            padded = Bitmap.createBitmap(paddedWidth, imageHeight, Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            return null;
        }
        buffer.rewind();
        padded.copyPixelsFromBuffer(buffer);

        Bitmap cropped = padded;
        if (paddedWidth != imageWidth) {
            try {
                cropped = Bitmap.createBitmap(padded, 0, 0, imageWidth, imageHeight);
            } catch (Throwable t) {
                cropped = padded;
            }
        }
        byte[] out = null;
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(256 * 1024);
            if (cropped.compress(Bitmap.CompressFormat.JPEG, 85, bytes)) {
                out = bytes.toByteArray();
            }
        } catch (Throwable ignored) {
        } finally {
            if (cropped != padded) {
                cropped.recycle();
            }
            padded.recycle();
        }
        return out;
    }

    private static File saveFile(Context context, byte[] jpeg) {
        File dir = captureDir(context);
        if (dir == null) {
            return null;
        }
        File file = new File(dir, "relay_" + System.currentTimeMillis() + ".jpg");
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(file);
            out.write(jpeg);
            out.flush();
        } catch (Throwable t) {
            return null;
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return file;
    }

    /** 캡처 저장 폴더 — 앱 전용 외부 폴더, 없으면 내부 폴더. */
    public static File captureDir(Context context) {
        File base = null;
        try {
            base = context.getExternalFilesDir(null);
        } catch (Throwable ignored) {
        }
        if (base == null) {
            base = context.getFilesDir();
        }
        if (base == null) {
            return null;
        }
        File captures = new File(base, "captures");
        if (!captures.exists() && !captures.mkdirs()) {
            return null;
        }
        return captures;
    }

    private static void releaseDisplayLocked() {
        if (virtualDisplay != null) {
            try {
                virtualDisplay.release();
            } catch (Throwable ignored) {
            }
            virtualDisplay = null;
        }
        if (imageReader != null) {
            try {
                imageReader.close();
            } catch (Throwable ignored) {
            }
            imageReader = null;
        }
    }

    private static void releaseLocked() {
        synchronized (LOCK) {
            releaseDisplayLocked();
            if (projection != null) {
                try {
                    projection.stop();
                } catch (Throwable ignored) {
                }
                projection = null;
            }
            width = 0;
            height = 0;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
