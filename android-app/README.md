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
`paste_text`, `focus_text`, `tap`, `swipe`(= `drag`), `scroll`, `wait`, `back`, `home`,
`screenshot`, `save_screenshot`, `clear_gallery`, `dump`, `payload`, `batch`

### 아이콘 버튼 — `click_text` 는 contentDescription 도 찾는다

유튜브 좋아요/구독, 인스타 하트/댓글, Chrome 닫기·파일 선택 같은 버튼은 `text` 가 비어 있고
`contentDescription` 만 있습니다. `click_text` 는 둘 다 검색하고, `dump` 는 각 항목에
`text`, `desc`(contentDescription), `label`(= text 또는 desc), `clickable`, `editable`,
`scrollable`, `bounds` 를 돌려줍니다.

```json
{"action":"click_text","text":"좋아요"}            // 글자 또는 desc 로 찾아 클릭
{"action":"click_text","desc":"좋아요"}            // desc 로만 찾기
{"action":"dump"}                                  // 화면 요소 목록 → 좌표 확인
```

### 좌표 터치 — `tap` / `swipe`

텍스트·desc 로도 특정할 수 없는 아이콘은 캡처·dump 로 좌표를 확인해 누릅니다.

```json
{"action":"tap","x":540,"y":960}                          // 픽셀 좌표
{"action":"tap","x":900,"y":400,"normalized":true}       // 0~1000 정규화 좌표
{"action":"tap","x":540,"y":960,"duration_ms":800}       // 길게 누르기
{"action":"swipe","x1":540,"y1":1500,"x2":540,"y2":500,"duration_ms":350}
```

결과에는 실제로 누른 픽셀(`tapped`), 화면 크기(`screen`)가 함께 돌아옵니다.

### 입력 — `input_text` / `paste_text`

Chrome 웹폼(`form.naver.com`)·인스타/유튜브 댓글창은 `ACTION_SET_TEXT` 가 true 를 돌려주고도
글자가 안 들어가는 경우가 있어, `input_text` 는 넣은 글자를 되읽어 확인하고 안 들어갔으면
클립보드 + `ACTION_PASTE` 로 다시 시도합니다.

```json
{"action":"input_text","text":"안녕하세요","hint":"댓글"}          // 자동(SET_TEXT → 붙여넣기)
{"action":"input_text","text":"안녕하세요","paste":true}          // 처음부터 붙여넣기
{"action":"paste_text","text":"안녕하세요","hint":"댓글"}         // 붙여넣기만
{"action":"focus_text","hint":"댓글"}                            // 포커스만
```

### 갤러리 저장 — `screenshot` + `save_gallery` / `save_screenshot`

캡처는 기존처럼 서버에 업로드되고, `save_gallery` 를 주면 폰 갤러리 `Pictures/NaverAuto` 에도
한 부 저장합니다(Android 10+ MediaStore, 8.0~9 는 공용 폴더 + MediaScanner, 권한 필요).
결과에 `saved_gallery_path`(예: `Pictures/NaverAuto/NaverAuto_20261203_201730_123.jpg`)가 들어갑니다.

```json
{"action":"screenshot","save_gallery":true}
{"action":"save_screenshot"}
{"action":"clear_gallery"}          // Pictures/NaverAuto 안의 이전 캡처 삭제 (removed 개수 반환)
```
