<#
  헤드유닛 에뮬레이터(DHU)를 USB로 연결된 폰에 붙여 띄운다.

  폰 준비 (최초 1회):
    1. USB 디버깅 켜고 PC에 연결, 디버깅 허용
    2. Android Auto 설정 → 맨 아래 버전을 10번 탭 → 개발자 설정 켜기
    3. 개발자 설정에서 "알 수 없는 출처" 켜기
    4. 오른쪽 위 메뉴(⋮) → "헤드 유닛 서버 시작"

  사용:
    .\tools\run-dhu.ps1            # DHU만 실행
    .\tools\run-dhu.ps1 -Install   # 디버그 APK 설치 후 DHU 실행
    .\tools\run-dhu.ps1 -Build -Install
#>
param(
    [switch]$Build,
    [switch]$Install,
    [string]$Config = (Join-Path $PSScriptRoot 'dhu-800x480.ini')
)
$ErrorActionPreference = 'Stop'

$root = Split-Path $PSScriptRoot -Parent
$sdk  = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { 'E:\Android\Sdk' }
$jdk  = 'E:\Android\jdk-21.0.13.1+2'
$adb  = Join-Path $sdk 'platform-tools\adb.exe'
$dhuDir = Join-Path $sdk 'extras\google\auto'

if ($Build) {
    if (-not $env:JAVA_HOME -and (Test-Path $jdk)) { $env:JAVA_HOME = $jdk }
    Push-Location $root
    try { & .\gradlew.bat assembleDebug; if ($LASTEXITCODE -ne 0) { throw 'build failed' } }
    finally { Pop-Location }
}

$devices = & $adb devices | Select-Object -Skip 1 | Where-Object { $_ -match '\tdevice$' }
if (-not $devices) { throw '연결된 폰이 없습니다 (adb devices 확인, USB 디버깅 허용)' }

if ($Install) {
    $apk = Join-Path $root 'app\build\outputs\apk\debug\app-debug.apk'
    & $adb install -r --user 0 $apk  # --user 0: 듀얼 메신저 사용자에는 안 깔리게
    if ($LASTEXITCODE -ne 0) { throw 'install failed' }
}

& $adb forward tcp:5277 tcp:5277
if ($LASTEXITCODE -ne 0) { throw 'adb forward failed' }

Write-Host "DHU 실행 ($Config). 폰에서 '헤드 유닛 서버 시작'이 켜져 있어야 합니다."
Push-Location $dhuDir
try { & .\desktop-head-unit.exe -c $Config }
finally { Pop-Location }
