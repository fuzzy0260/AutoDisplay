# 릴리스 APK 를 "Play 스토어에서 설치한 앱"처럼 설치한다 (설치 출처 = com.android.vending).
# Android Auto 는 스토어 출처 앱만 기본으로 보여 주므로, AA 개발자 설정의 "알 수 없는 출처" 없이도 뜬다.
# 디버그 빌드와 서명이 달라서, 디버그 빌드가 깔려 있으면 먼저 지워야 한다 (설정/즐겨찾기/Shizuku 허용 초기화).
param(
    [string]$Apk = "$PSScriptRoot\..\release\AutoDisplay-0.3.apk",
    [switch]$Uninstall
)
$adb = "E:\Android\Sdk\platform-tools\adb.exe"
if ($Uninstall) { & $adb uninstall kr.pe.podo.autodisplay }
# --user 0: 지정하지 않으면 삼성 듀얼 메신저(별도 사용자 95) 쪽에도 깔려 아이콘이 둘 생긴다
& $adb install -r --user 0 -i com.android.vending $Apk
& $adb shell pm list packages -i kr.pe.podo.autodisplay
