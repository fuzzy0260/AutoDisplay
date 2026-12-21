# AutoDisplay

Android Auto에서 다른 앱(내비 등)을 쓰게 해 주는 앱입니다. 가상 디스플레이를 만들어 고른 앱을 그 위에서 실행하고, 화면을 AA로 보내면서 AA의 터치를 그 앱으로 넘깁니다.

## 기능
- **AA 화면 전체 사용**: 실행할 때 AA가 앱에 보여 주는 영역 크기(태스크바 제외, 보통 800x400)로 가상 디스플레이를 만듭니다. 분할 화면(옆에 음악 카드)에서 실행하면 그 영역 비율로 만듭니다.
- **비율이 바뀌면 꽉 채우기**: 실행 중에 분할 화면·작은 창 등으로 AA 영역이 바뀌어도 앱 화면 크기는 그대로 두고, 비율을 무시하고 그 영역에 꽉 채워 그립니다. 터치도 같은 비율로 맞춥니다(앱이 재생성되지 않음).
- **세로 모니터**: 세로 AA 화면에서는 상단에 방향 토글이 생깁니다. 누르면 앱이 새로 실행됩니다.
  - **세로 꽉 채우기**(기본값): Atlan 같은 가로 고정 앱도 시스템 레터박스 없이 세로로 꽉 채웁니다(아래 참고).
  - **가로 캔버스**: 화면 폭의 가로형 화면(높이 = 폭 x 0.6)을 가운데에 비율 유지로 띄웁니다.
- **방향 고정 앱은 돌아가지 않음**: 세로 전용 앱(치지직 등)이 가상 디스플레이를 세로로 돌리지 못하게 해서, AA 화면에 옆으로 눕지 않고 가운데에 똑바로 나옵니다.
- **태블릿 모드 (앱별)**: 폰 앱에서 앱을 고르고 "태블릿 모드"를 켜면, 그 앱은 디스플레이 밀도를 낮춰 폭 600dp 이상의 태블릿 크기 화면으로 띄웁니다. Android 16은 이 크기부터 앱의 방향 고정을 무시해서, 세로 전용 앱도 가로 전체를 씁니다. 대신 글씨와 버튼이 작아집니다. 설정은 앱(패키지)마다 저장되고, 그 앱이 떠 있을 때 바꾸면 바로 다시 띄웁니다.
- **AA 첫 화면 그리드**: 윗줄은 즐겨찾기 5칸, 아랫줄은 최근 실행 5칸입니다. 칸을 누르면 그 앱이 전체 화면으로 뜹니다. 분할 화면·세로 화면에서도 보이는 영역 안에 배치됩니다.
  - 즐겨찾기는 폰 앱에서 관리합니다(앱 선택 옆 ☆ 추가 / ★ 빼기). 최근 실행은 자동으로 채워집니다.
- **AA 버튼** (오른쪽 위, AA가 몇 초 뒤 자동으로 숨김)
  - **방향**(세로 화면에서만): 세로 꽉 채우기 / 가로 캔버스 전환, 앱 재실행.
  - **뒤로**: 띄운 앱에 뒤로 키를 보냅니다.
  - **소리 토글**: 내비 화살표 아이콘이면 앱 소리를 내비 안내 채널로 보내고, 음표 아이콘이면 원래대로 둡니다.
- **자동 복귀**: 띄운 앱이 종료되면(예: 뒤로 두 번) 약 1초 안에 디스플레이를 정리하고 AA 첫 화면으로 돌아갑니다.
- **내비 안내 채널로 소리 보내기**: Atlan처럼 안내 음성을 일반 미디어로 내는 앱도, AA에서 라디오·음악 위에 안내로 나오게 합니다(아래 참고).
- **포커스 유지**: AA에서 다른 앱으로 갔다 와도 띄운 앱이 죽지 않고 그 상태 그대로입니다.
- **폰 앱**: 앱 선택, 시작/중지/뒤로, 크기·dpi 설정, 즐겨찾기, 미리보기(멀티터치 그대로 전달).

## 요구 사항
- Android 13(API 33) 이상 폰
- [Shizuku](https://shizuku.rikka.app/) 설치 후 실행(무선 디버깅 또는 adb), AutoDisplay 허용. 루트 모드는 테스트하지 않았습니다.

## 설치
[Releases](https://github.com/fuzzy0260/AutoDisplay/releases)에서 APK를 받습니다.

- **AAEnabler**로 설치하거나,
- PC에서 Play 스토어 출처로 설치합니다. 스토어 출처 앱은 AA 개발자 설정의 "알 수 없는 출처"를 켜지 않아도 AA 목록에 뜨는 것이 정상입니다(이 앱으로는 아직 확인하지 않음).
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\tools\install-release.ps1 -Apk <받은 APK 경로>
  ```
- adb로 직접 깔 때는 `--user 0`을 붙이세요. 안 붙이면 삼성 듀얼 메신저 쪽에도 한 벌 깔려 아이콘이 둘 생깁니다.
- 릴리스와 디버그 빌드는 서명이 달라서 서로 덮어 설치할 수 없습니다. 바꾸려면 먼저 지워야 하고, 설정·즐겨찾기가 초기화됩니다(스크립트의 `-Uninstall`).

## 사용
1. Shizuku를 실행하고 폰에서 AutoDisplay를 엽니다 → **[권한]** → 허용
2. 자주 쓰는 앱을 골라 **☆ 추가**로 즐겨찾기에 넣습니다.
3. 차에 연결해 AA에서 AutoDisplay를 열고, 그리드에서 앱을 누릅니다.
4. 멈출 때는 폰에서 **[중지]**를 누르거나, 앱을 뒤로 종료하면 그리드로 돌아갑니다.

폰에서 **[시작]**을 눌러 먼저 실행해 두면 아래 미리보기에서 바로 확인할 수 있고, AA를 열면 그 화면이 그대로 뜹니다.

## 구조

```
[Android Auto]  Surface + 제스처(onClick/onScroll/onFling/onScale)
      │
car/DisplayScreen ── NavigationTemplate(방향·소리·뒤로 버튼), SurfaceCallback
  ├─ LauncherPainter/Renderer : 실행 중이 아닐 때 그리드를 그려 Surface에 직접 출력(EGL)
      │
core/DisplaySession (프로세스 싱글턴, 포그라운드 서비스가 프로세스를 유지)
  ├─ SurfaceRelay   : VirtualDisplay → SurfaceTexture → (GL) → 지금 붙은 출력 Surface
  ├─ TouchInjector  : raw 전달 / 제스처를 MotionEvent로 합성
  ├─ 앱 종료 감시   : 디스플레이의 태스크 수를 0.7초마다 확인, 비면 자동 중지
  └─ Privileged     : Shizuku UserService 바인딩
      │  Binder (Surface를 Parcel로 그대로 전달)
shell/DisplayUserService  (Shizuku, uid 2000)
  ├─ DisplayManager.createVirtualDisplay (PUBLIC|TRUSTED|OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED|OWN_FOCUS ...)
  ├─ am start --display N -n <component>
  ├─ InputManager(Global).injectInputEvent + setDisplayId
  └─ AudioRedirector : 띄운 앱 소리를 내비 안내 채널로 재생
```
앱 프로세스가 죽으면 shell 서비스도 디스플레이와 오디오 설정을 정리하고 종료합니다.

### 포커스를 잃었다 돌아와도 앱이 안 죽는 이유
- VirtualDisplay는 AA Surface가 아니라 **앱이 소유한 SurfaceTexture**에 그립니다. AA Surface가 사라지면 GL 출력만 끊기고, 디스플레이는 켜진 채로 내비 앱도 계속 resumed 상태입니다.
- 출력이 없어도 `updateTexImage()`로 프레임을 계속 소비해서 생산자 쪽이 막히지 않습니다.
- **가상 기기(VirtualDeviceManager)의 디스플레이로 생성**: 폰 화면과 다른 디스플레이 그룹이 돼서, 폰 화면이 꺼져도 절전되지 않습니다. 일반 VirtualDisplay 는 `OWN_DISPLAY_GROUP` 을 줘도 삼성 Android 16 에서 폰 화면 그룹에 묶여, 화면이 꺼지면 앱이 멈췄습니다. 가상 기기를 만들려면 CompanionDevice 연결이 필요해서 shell 이름으로 가상 연결(`02:a0:d1:5b:00:01`) 하나를 만들어 재사용합니다. 실패하면 예전 방식으로 만듭니다.
- `ALWAYS_UNLOCKED`: 잠금화면 때문에 액티비티가 stop되지 않습니다.
- `OWN_FOCUS`(14+): 폰 화면을 만져도 이 디스플레이의 포커스를 빼앗기지 않습니다.

### 화면 크기
- "AA 화면에 자동 맞춤"이 켜져 있으면, 실행 시점에 AA가 알려 주는 보이는 영역(`onVisibleAreaChanged`, 없으면 Surface 전체) 크기로 디스플레이를 만들거나 한 번 `VirtualDisplay.resize`합니다. 그 뒤로는 크기를 고정하고, [중지]하면 풀립니다.
  - 위쪽 버튼이 나왔다 숨으며 바뀌는 윗변과 가장자리 몇 픽셀 여백은 무시합니다.
- 실행 중 AA 영역이 바뀌면 리사이즈 대신 GL에서 그 영역에 **비율을 무시하고 꽉 채워** 그립니다(폰 미리보기는 비율 유지).
- 자동 맞춤을 끄면 설정한 크기를 그대로 씁니다.

### 세로 화면에서 가로 고정 앱 꽉 채우기
Atlan처럼 가로로 고정된 앱은 세로 디스플레이에 띄우면 Android가 가운데 가로 띠로 레터박스를 칩니다(`letterboxReason=FIXED_ORIENTATION`). 세로 꽉 채우기 모드에서는 실행 직전에 shell 권한으로 그 앱에 호환성 설정 `UNIVERSAL_RESIZABLE_BY_DEFAULT`(357141415)를 켜서 방향·비율 고정을 무시하게 합니다. 가로 캔버스 모드로 실행하면 기본값으로 되돌립니다.
- 상태가 다를 때만 바꿉니다. 이 설정을 바꾸면 시스템이 그 앱 프로세스를 종료합니다.
- 켜져 있는 동안에는 폰에서 그 앱을 열어도 방향 고정이 풀릴 수 있습니다.
- 원래 크기 조절이 되는 앱(YouTube 등)은 이 설정 없이도 꽉 찹니다.

### 세로 전용 앱 (방향 고정 무시, 태블릿 모드)
- 디스플레이를 만들 때마다 `cmd window set-ignore-orientation-request -d <id> true` 를 걸어, 앱이 방향을 요청해도 디스플레이가 돌지 않게 합니다. 돌아가면 AA 쪽에는 화면이 옆으로 누운 채 나왔습니다.
- 그대로면 세로 전용 앱은 가운데 세로 띠(`FIXED_ORIENTATION` 레터박스)로 나옵니다. `UNIVERSAL_RESIZABLE_BY_DEFAULT` 는 화면 폭이 600dp 이상일 때만 효과가 있어서, 800x400@160(400dp)에서는 레터박스가 남습니다.
- 태블릿 모드는 밀도를 `짧은 변 x 160 / 600` 이하로 낮춥니다(800x400 이면 106dpi, 604dp). 크기가 바뀌어도 다시 계산합니다.
- 모든 앱을 `UNIVERSAL_RESIZABLE_BY_DEFAULT` 를 켠 상태로 실행합니다(태블릿 모드에서 방향 고정을 풀려면 필요).

### 터치
- 폰 미리보기: raw MotionEvent를 그대로 전달합니다(멀티터치 포함).
- AA 좌표는 화면을 그린 계산(꽉 채우기 또는 레터박스)을 거꾸로 적용해 디스플레이 좌표로 바꿉니다. 레터박스 검은 여백을 누른 건 앱에 넘기지 않습니다.
- AA: Car App Library는 raw 터치를 주지 않습니다. 그래서 탭은 DOWN/UP, 스크롤은 드래그, 플링은 빠른 밀기, 스케일은 두 손가락 핀치로 합성합니다. **길게 누르기와 누른 채 드래그는 불가능합니다**(라이브러리 한계).

### 내비 안내 채널로 소리 보내기
AA는 앱 소리를 용도(usage)별로 나눠 차로 보냅니다. `USAGE_MEDIA`는 음악 채널, `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`는 안내 채널입니다. Atlan은 안내 음성을 `USAGE_MEDIA`로 내서 음악 채널로 나가고, 라디오를 들을 때는 안내가 묻히거나 음원이 바뀝니다. 남의 앱 usage는 바꿀 수 없어서 shell 권한으로 이렇게 처리합니다.
1. 그 앱 uid의 소리를 loopback-render 오디오 믹스로 **복사**해 받습니다. AA가 먼저 걸어 둔 믹스가 원래 소리를 가져가기 때문에, 가로채기 대신 복사본을 받습니다.
2. 그 앱의 플레이어 음량을 0으로 만들어 음악 채널로는 소리가 안 나가게 합니다. 복사본은 음량을 적용하기 전에 떠지므로 영향이 없습니다.
3. 받은 소리를 안내 용도로 다시 재생합니다. 소리가 날 때만 안내 우선권(may-duck)을 잡아, AA가 그동안 라디오·음악을 줄입니다.

Atlan은 다른 앱의 캡처를 거부하도록 표시하고 소리를 냅니다. 그걸 넘어서는 특권 캡처는 16kHz까지만 허용돼서, 안내 음성은 16kHz 모노로 다시 나갑니다.

## 빌드
Android Studio에서 이 폴더를 열거나, 커맨드라인에서 빌드합니다(JDK 17~21 필요, Gradle 8.9는 JDK 26에서 실행되지 않음). `local.properties`에 `sdk.dir`이 필요합니다(git에는 포함하지 않음).

```powershell
$env:JAVA_HOME = 'E:\Android\jdk-21.0.13.1+2'
.\gradlew.bat assembleDebug     # 디버그
.\gradlew.bat assembleRelease   # 릴리스 (서명 정보 필요)
```

릴리스 서명은 프로젝트 루트의 `keystore.properties`에서 읽습니다. 이 파일과 키는 git에 올리지 않습니다.
```
storeFile=E:/Android/keys/autodisplay-release.jks
storePassword=...
keyAlias=autodisplay
keyPassword=...
```
숨은 API를 리플렉션으로 많이 불러서 축소·난독화(minify)는 끄고 빌드합니다.

## 헤드유닛 에뮬레이터(DHU)로 테스트
[tools/run-dhu.ps1](tools/run-dhu.ps1)은 APK를 설치하고, adb 포워딩을 건 다음, 800x480 터치 DHU([tools/dhu-800x480.ini](tools/dhu-800x480.ini))를 띄웁니다.

다른 화면 설정도 있습니다. DHU를 직접 띄울 때 `-c`로 넘기세요.
- [tools/dhu-1280x480.ini](tools/dhu-1280x480.ini), [tools/dhu-1920x720.ini](tools/dhu-1920x720.ini): 와이드 화면, 음악 카드가 옆에 붙는 분할 화면 확인용 (DHU 여백 키는 `marginheight`/`marginwidth`)
- [tools/dhu-portrait.ini](tools/dhu-portrait.ini): 720x1280 세로 화면, 방향 토글 확인용

폰 준비(최초 1회): USB 디버깅 허용 → Android Auto 설정에서 버전을 10번 탭해 개발자 설정 켜기 → "알 수 없는 출처" 켜기 → 메뉴(⋮)에서 **헤드 유닛 서버 시작**

```powershell
powershell -ExecutionPolicy Bypass -File .\tools\run-dhu.ps1 -Build -Install
```
DHU 연결이 끊기면 폰에서 헤드 유닛 서버를 껐다 켜야 다시 붙습니다.

## 디버깅
```
adb logcat -s AutoDisplay.Shell AutoDisplay.Session AutoDisplay.Relay AutoDisplay.Car AutoDisplay.Audio AutoDisplay.Priv
adb shell dumpsys display | grep -i AutoDisplay
adb shell dumpsys audio | grep -A12 "Audio policies"
```
- `createVirtualDisplay flags=... failed` 로그가 나오면 해당 플래그를 쓸 권한이 없는 기기입니다. 자동으로 더 적은 플래그로 다시 시도합니다.
- 앱이 메인 화면에 뜨면: 이미 메인 화면에서 실행 중이던 태스크입니다. **실행 전 강제종료**를 켜세요.
- 앱을 재설치한 직후 AA에 "응답하지 않습니다"가 뜨거나 화면이 멈추면, AA에서 다른 앱에 갔다 오세요. AA가 죽은 이전 프로세스의 화면을 붙잡고 있어서 생기는 일이고, 평소 사용에서는 생기지 않습니다.

## 알려진 한계
- AA 버튼은 AA가 몇 초 뒤 숨깁니다. 숨은 상태에서는 화면을 한 번 탭해 꺼낸 뒤 눌러야 하고, 그 첫 탭은 띄운 앱에도 들어갑니다.
- FLAG_SECURE 화면은 검게 나옵니다.
- 처음 AA 크기에 맞출 때 한 번 리사이즈하면 대상 앱에 configuration change가 일어나 액티비티가 재생성될 수 있습니다(그 뒤로는 리사이즈하지 않음).
- 꽉 채우기는 비율을 무시하므로, AA 영역 비율이 실행 때와 많이 다르면 화면이 늘어나 보입니다. 원래 비율로 보려면 그 상태에서 앱을 다시 실행하세요.
- 800x480처럼 작은 화면의 분할 카드를 누르면 AA가 먼저 전체 화면으로 펼쳐서, 첫 탭은 앱에 가지 않습니다.
- 안내 채널로 보내는 소리는 16kHz 모노이고, 아주 짧게 늦을 수 있습니다.
- Play 스토어 배포 불가(사이드로드 전용).
