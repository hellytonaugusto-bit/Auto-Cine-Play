<#
.SYNOPSIS
  Compila o VIDEON 100% localmente no notebook (JDK 17 + Gradle 8.10.2 + Android SDK 35)
  e instala + abre automaticamente no Windows Subsystem for Android (WSA) sem subir nada pro GitHub!

.EXAMPLE
  .\build-and-test-local.ps1
  .\build-and-test-local.ps1 -Release
  .\build-and-test-local.ps1 -SkipBuild
#>
param(
    [switch]$Release,
    [switch]$SkipBuild,
    [string]$AdbTarget = "127.0.0.1:58526"
)

$ErrorActionPreference = "Continue"

$baseDir = Join-Path $env:LOCALAPPDATA "Android"
$jdkDir = Join-Path $baseDir "jdk-17"
$sdkDir = Join-Path $baseDir "Sdk"
$gradleBat = Join-Path $baseDir "gradle-8.10.2\bin\gradle.bat"
$adb = if (Test-Path "C:\platform-tools\adb.exe") { "C:\platform-tools\adb.exe" } elseif (Test-Path "$sdkDir\platform-tools\adb.exe") { "$sdkDir\platform-tools\adb.exe" } else { "adb" }

$env:JAVA_HOME = $jdkDir
$env:ANDROID_HOME = $sdkDir
$env:ANDROID_SDK_ROOT = $sdkDir
$env:PATH = "$jdkDir\bin;$baseDir\gradle-8.10.2\bin;$env:PATH"

$task = if ($Release) { "assembleRelease" } else { "assembleDebug" }
$apkDir = if ($Release) { "app\build\outputs\apk\release" } else { "app\build\outputs\apk\debug" }

if (-not $SkipBuild) {
    Write-Host "=== [1/3] Compilando VIDEON localmente ($task)... ===" -ForegroundColor Cyan
    & $gradleBat $task --build-cache
    if ($LASTEXITCODE -ne 0) {
        Write-Host "ERRO na compilacao local!" -ForegroundColor Red
        exit 1
    }
} else {
    Write-Host "=== [1/3] Usando APK ja compilado em $apkDir ===" -ForegroundColor Cyan
}

$apk = Get-ChildItem -Path $apkDir -Filter "*x86_64*.apk" -ErrorAction SilentlyContinue | Select-Object -First 1
if (-not $apk) {
    Write-Host "ERRO: APK x86_64 nao encontrado em $apkDir" -ForegroundColor Red
    exit 1
}

Write-Host "=== [2/3] Acordando WSA e conectando em $AdbTarget... ===" -ForegroundColor Cyan
$wsa = "$env:LOCALAPPDATA\Microsoft\WindowsApps\WsaClient.exe"
$devices = (& $adb devices 2>&1) -join "`n"
$targetPattern = [regex]::Escape($AdbTarget) + "\s+device"

if (($devices -notmatch $targetPattern) -and (Test-Path $wsa) -and ($AdbTarget -eq "127.0.0.1:58526")) {
    Start-Process $wsa -ArgumentList "/launch wsa://com.android.settings" -ErrorAction SilentlyContinue
}

$connected = $false
for ($attempt = 1; $attempt -le 20; $attempt++) {
    & $adb connect $AdbTarget 2>&1 | Out-Null
    $devices = (& $adb devices 2>&1) -join "`n"
    if ($devices -match $targetPattern) {
        Write-Host "Conectado ao WSA ($AdbTarget) com sucesso!" -ForegroundColor Green
        $connected = $true
        break
    }
    if ($devices -match ([regex]::Escape($AdbTarget) + "\s+unauthorized")) {
        Write-Host "  Aguardando autorizacao na tela do WSA (clique em Permitir)..." -ForegroundColor Yellow
    } else {
        Write-Host "  Aguardando inicializacao do WSA ($attempt/20)..." -ForegroundColor DarkGray
    }
    Start-Sleep -Seconds 2
}

if (-not $connected) {
    Write-Host "ERRO: Nao foi possivel conectar ao WSA em $AdbTarget." -ForegroundColor Red
    Write-Host "Abra 'Subsistema Windows para Android' -> Configuracoes avancadas -> Modo de desenvolvedor e tente novamente." -ForegroundColor Yellow
    exit 1
}

Write-Host "Instalando $($apk.Name)..." -ForegroundColor Cyan
$installOut = (& $adb -s $AdbTarget install -r -d -g $apk.FullName 2>&1) -join "`n"
if ($installOut -match "INSTALL_FAILED_UPDATE_INCOMPATIBLE|INSTALL_FAILED_VERSION_DOWNGRADE") {
    Write-Host "Assinatura ou versao diferente (Release GitHub -> Build Local). Reinstalando limpo no WSA..." -ForegroundColor Yellow
    & $adb -s $AdbTarget uninstall com.videon.player 2>&1 | Out-Null
    $installOut = (& $adb -s $AdbTarget install -g $apk.FullName 2>&1) -join "`n"
}
Write-Host $installOut
if ($installOut -notmatch "Success") {
    Write-Host "ERRO ao instalar APK no WSA!" -ForegroundColor Red
    exit 1
}

& $adb -s $AdbTarget shell appops set com.videon.player SYSTEM_ALERT_WINDOW allow 2>$null
& $adb -s $AdbTarget shell appops set com.videon.player WRITE_SETTINGS allow 2>$null
& $adb -s $AdbTarget shell appops set com.videon.player MANAGE_EXTERNAL_STORAGE allow 2>$null

Write-Host "=== [3/3] Abrindo VIDEON no seu notebook... ===" -ForegroundColor Green
& $adb -s $AdbTarget shell am force-stop com.videon.player 2>$null
& $adb -s $AdbTarget shell am start -n com.videon.player/com.autocine.player.MainActivity | Out-Host
Write-Host "PRONTO! Teste a vontade no WSA antes de subir pro GitHub." -ForegroundColor Green
