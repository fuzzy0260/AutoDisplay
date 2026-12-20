# AutoDisplay

VirtualDisplay를 만들어 지정한 앱(내비 등)을 그 위에서 실행하고, 화면을 Android Auto(또는 폰 미리보기)로 스트리밍하면서 터치를 넘기는 앱입니다.

## 구조

```
[Android Auto]  Surface + 제스처(onClick/onScroll/onFling/onScale)
      │
car/DisplayScreen ── NavigationTemplate, SurfaceCallback
      │
core/DisplaySession (프로세스 싱글턴, 포그라운드 서비스가 프로세스를 유지)
  ├─ SurfaceRelay   : VirtualDisplay → SurfaceTexture → (GL) → 지금 붙은 출력 Surface
  ├─ TouchInjector  : raw 전달 / 제스처를 MotionEvent로 합성
  └─ Privileged     : Shizuku UserService 바인딩
      │  Binder (Surface를 Parcel로 그대로 전달)
shell/DisplayUserService  (Shizuku, uid 2000)
  ├─ DisplayManager.createVirtualDisplay (PUBLIC|TRUSTED|OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED|OWN_FOCUS ...)
  ├─ am start --display N -n <component>
  └─ InputManager(Global).injectInputEvent + setDisplayId
```

### 포커스를 잃었다 돌아와도 앱이 안 죽는 이유
- VirtualDisplay는 AA Surface가 아니라 **앱이 소유한 SurfaceTexture**에 그립니다. AA Surface가 사라지면 GL 출력만 끊기고, 디스플레이는 켜진 채로 내비 앱도 계속 resumed 상태입니다.
- 출력이 없어도 `updateTexImage()`로 프레임을 계속 소비해서 생산자 쪽이 막히지 않습니다.
- `OWN_DISPLAY_GROUP`: 폰 화면이 꺼져도 이 디스플레이는 꺼지지 않습니다.
- `ALWAYS_UNLOCKED`: 잠금화면 때문에 액티비티가 stop되지 않습니다.
- `OWN_FOCUS`(14+): 폰 화면을 만져도 이 디스플레이의 포커스를 빼앗기지 않습니다.
- 상태는 Screen/Session이 아니라 `DisplaySession`에 있고, 포그라운드 서비스(`DisplayHostService`)가 프로세스를 유지합니다.

### 화면 크기
- AA의 `onStableAreaChanged`(태스크바·템플릿 UI를 뺀 영역)를 받아서, "AA 화면에 자동 맞춤"이 켜져 있으면 그 크기로 `VirtualDisplay.resize`를 호출합니다(400ms 디바운스).
- 끄면 설정한 크기를 그대로 두고 GL에서 비율을 유지해 레터박스로 그립니다.

### 터치
- 폰 미리보기: raw MotionEvent를 그대로 전달합니다(멀티터치 포함).
- AA: Car App Library는 raw 터치를 주지 않습니다. 그래서 탭은 DOWN/UP, 스크롤은 화면 가운데에서 시작하는 드래그, 플링은 드래그 끝을 빠르게 밀기, 스케일은 두 손가락 핀치로 합성합니다. **길게 누르기와 누른 채 드래그는 불가능합니다**(라이브러리 한계).

## 요구 사항
- Android 13(API 33) 이상 폰
- [Shizuku](https://shizuku.rikka.app/) 설치 후 실행(무선 디버깅 또는 adb). 루트 모드는 테스트하지 않았습니다.
- Android Auto 개발자 설정에서 **알 수 없는 출처** 켜기(AA 설정 → 버전을 10번 탭 → 우측 상단 메뉴 → 개발자 설정)

## 빌드
Android Studio에서 이 폴더를 열거나, 커맨드라인에서 빌드합니다(JDK 17~21 필요, Gradle 8.9는 JDK 26에서 실행되지 않음).

```powershell
$env:JAVA_HOME = 'E:\Android\jdk-21.0.13.1+2'
.\gradlew.bat assembleDebug
```
`local.properties`에 `sdk.dir`이 필요합니다(git에는 포함하지 않음).

## 헤드유닛 에뮬레이터(DHU)로 테스트
[tools/run-dhu.ps1](tools/run-dhu.ps1)은 APK를 설치하고, adb 포워딩을 건 다음, 800x480 터치 DHU([tools/dhu-800x480.ini](tools/dhu-800x480.ini))를 띄웁니다.

폰 준비(최초 1회): USB 디버깅 허용 → Android Auto 설정에서 버전을 10번 탭해 개발자 설정 켜기 → "알 수 없는 출처" 켜기 → 메뉴(⋮)에서 **헤드 유닛 서버 시작**

```powershell
powershell -ExecutionPolicy Bypass -File .\tools\run-dhu.ps1 -Build -Install
```

## 사용
1. Shizuku를 실행하고 AutoDisplay를 엽니다 → **[권한]** → 허용
2. 앱을 고르고 크기/dpi를 정한 뒤 **[시작]** → 아래 미리보기에 앱이 뜨고 터치가 동작하는지 확인
3. 차에 연결 → AA 런처에서 AutoDisplay 실행. 실행 중이 아니면 stable area 크기로 자동 시작합니다.
4. AA 액션: **뒤로**(BACK 키를 가상 디스플레이로 보냄), **재실행**(앱 다시 실행)

## 디버깅
```
adb logcat -s AutoDisplay.Shell AutoDisplay.Session AutoDisplay.Relay AutoDisplay.Car AutoDisplay.Priv
adb shell dumpsys display | grep -i AutoDisplay
```
- `createVirtualDisplay flags=... failed` 로그가 나오면 해당 플래그를 쓸 권한이 없는 기기입니다. 자동으로 더 적은 플래그로 다시 시도합니다.
- 앱이 메인 화면에 뜨면: 이미 메인 화면에서 실행 중이던 태스크입니다. **실행 전 강제종료**를 켜세요.

## 알려진 한계
- FLAG_SECURE 화면은 검게 나옵니다.
- 리사이즈하면 대상 앱에 configuration change가 일어나 액티비티가 재생성될 수 있습니다.
- Play 스토어 배포 불가(사이드로드 전용).
