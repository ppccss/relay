# 네이버자동 (com.example.naverauto) — Android 8.0+

폰이 중계 서버에 "할 일 있나요?" 하고 물어보고, 서버가 준 작업(페이지 열기·버튼 누르기·글자 입력·
스크롤·화면 캡처)을 접근성 서비스로 대신 실행합니다.

## 빌드

```bash
cd android-app
gradle assembleDebug          # 결과: app/build/outputs/apk/debug/app-debug.apk
```

GitHub Actions(`.github/workflows/build-apk.yml`)가 같은 빌드를 자동으로 돌리고
APK 를 `naver-auto-relay-debug` 아티팩트로 올립니다.

- `minSdk 26` (Android 8.0 Oreo), `compileSdk 34`, `targetSdk 33`
- AGP 8.5.2 / Gradle 8.7 / JDK 17
- 외부 라이브러리 없음 (`org.json`, `HttpURLConnection` 만 사용)

## 보안 — API 키는 코드에 없습니다

이 저장소는 공개 저장소입니다. `RELAY_API_KEY` 는 어디에도 넣지 않았습니다.
앱을 설치한 뒤 **「③ 중계 설정」** 화면에서 서버 주소와 API 키를 직접 입력하세요.
(키는 그 폰의 앱 내부 저장소에만 남습니다.)

## 폰에서 준비하기

1. 앱 실행 → **① 접근성 설정 열기** → 설치된 앱 → 네이버자동 → 켜기
2. **③ 중계 설정** → 서버 주소(비우면 `https://naver-auto-relay.onrender.com`) + API 키 →
   저장 → **연결 테스트** → "연결 성공"
3. Android 8.0~10 이면 **② 화면 캡처 권한 허용** 을 한 번 누릅니다.
   (Android 11+ 는 접근성만으로 캡처되므로 필요 없습니다.)
4. **④ 중계 시작** → 알림에 "중계 대기 중"이 보이면 정상

## 화면 캡처 방식

| 안드로이드 | 방식 |
| --- | --- |
| 11 (API 30) 이상 | 접근성 `takeScreenshot()` — 권한 허용 불필요 |
| 8.0~10 (API 26~29) | `MediaProjection` + `VirtualDisplay` + `ImageReader` → JPEG |

`MediaProjection` 은 포그라운드 서비스(`mediaProjection|dataSync`)가 붙잡고 있고,
재부팅하면 사라지므로 앱에서 한 번 더 허용해야 합니다.

## 지원하는 작업(action)

`open_url`, `open_naver`, `launch_package`, `click_text`, `input_text`(= `set_text`),
`scroll`, `wait`, `back`, `home`, `screenshot`, `dump`, `payload`, `batch`
