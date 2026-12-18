<#
.SYNOPSIS
  Simulador e instalador local do VIDEON no notebook Windows (via WSA ou Emulador Android).
  Permite testar o APK nativo real (libVLC, gestos, performance, RAM e Auto-Update) sem descer até o carro.

.EXAMPLE
  .\test-local.ps1
  .\test-local.ps1 -ApkPath ".\release-dist\videon-x86_64-release.apk"
  .\test-local.ps1 -PushVideosFolder "C:\Users\Hellyton\Videos"
#>
param(
    [string]$ApkPath = "",
    [string]$PushVideosFolder = "",
    [string]$AdbTarget = "127.0.0.1:58526"
)

$ErrorActionPreference = "Continue"

$adb = if (Test-Path "C:\platform-tools\adb.exe") {
    "C:\platform-tools\adb.exe"
} else {
    (Get-Command adb -ErrorAction SilentlyContinue).Source
}

if (-not $adb) {
    Write-Host "ERRO: adb.exe não encontrado em C:\platform-tools\adb.exe." -ForegroundColor Red
    exit 1
}

Write-Host "=== VIDEON — Simulador Local (Windows WSA / Emulador) ===" -ForegroundColor Cyan

# 1. Inicia o Windows Subsystem for Android (WSA) se instalado e aguarda a porta ADB ficar pronta (ate 30s)
$wsa = "$env:LOCALAPPDATA\Microsoft\WindowsApps\WsaClient.exe"
if ((Test-Path $wsa) -and ($AdbTarget -eq "127.0.0.1:58526")) {
    Write-Host "[1/5] Iniciando Windows Subsystem for Android (WSA)..." -ForegroundColor Yellow
    Start-Process $wsa -ArgumentList "/launch wsa://com.android.settings" -ErrorAction SilentlyContinue
}

Write-Host "[2/5] Aguardando ADB em $AdbTarget..." -ForegroundColor Yellow
$connected = $false
for ($attempt = 1; $attempt -le 15; $attempt++) {
    $out = (& $adb connect $AdbTarget 2>&1) -join "`n"
    $devices = (& $adb devices) -join "`n"
    if ($devices -match "\tdevice") {
        Write-Host "Conectado ao WSA/Emulador com sucesso!" -ForegroundColor Green
        $connected = $true
        break
    }
    if ($devices -match "\tunauthorized") {
        Write-Host "  Aguardando autorizacao na tela do WSA (clique em Permitir)..." -ForegroundColor Yellow
    } else {
        Write-Host "  Aguardando inicializacao do subsistema ($attempt/15)..." -ForegroundColor DarkGray
    }
    Start-Sleep -Seconds 2
}

if (-not $connected) {
    Write-Host ""
    Write-Host "Nenhum emulador/WSA conectado ainda!" -ForegroundColor Red
    Write-Host "Dica WSA: na janela 'Subsistema Windows para Android' -> Configuracoes avancadas -> clique em 'Gerenciar configuracoes de desenvolvedor' (isso liga a VM do Android) e rode novamente." -ForegroundColor Yellow
    Write-Host "Dica Emulador: se usar Android Studio / BlueStacks / LDPlayer, passe -AdbTarget 127.0.0.1:5555" -ForegroundColor Yellow
    exit 1
}

# 2. Baixa automaticamente o APK x86_64 mais recente do GitHub Releases se nenhum caminho local foi passado
if ([string]::IsNullOrWhiteSpace($ApkPath)) {
    $localDir = Join-Path $PSScriptRoot "local-test"
    if (-not (Test-Path $localDir)) { New-Item -ItemType Directory -Path $localDir | Out-Null }
    $ApkPath = Join-Path $localDir "videon-x86_64-release.apk"
    $url = "https://github.com/hellytonaugusto-bit/Auto-Cine-Play/releases/latest/download/videon-x86_64-release.apk"
    Write-Host "[3/5] Baixando última versão Release x86_64 do GitHub..." -ForegroundColor Yellow
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    & curl.exe -L -f -o $ApkPath $url
    if ($LASTEXITCODE -ne 0) {
        Write-Host "ERRO ao baixar $url (verifique se o workflow do GitHub Actions já concluiu e publicou o Release, ou se o repositório é privado)." -ForegroundColor Red
        exit 1
    }
}

if (-not (Test-Path $ApkPath)) {
    Write-Host "ERRO: APK não encontrado em $ApkPath" -ForegroundColor Red
    exit 1
}

# 3. Instala o APK real especificando o alvo (-s $AdbTarget) para evitar erro "more than one device"
Write-Host "[4/5] Instalando VIDEON ($ApkPath)..." -ForegroundColor Yellow
& $adb -s $AdbTarget install -r -g $ApkPath | Out-Host

# Concede permissões de brilho/sobreposição para testar tudo imediatamente no notebook
& $adb -s $AdbTarget shell appops set com.videon.player SYSTEM_ALERT_WINDOW allow 2>$null
& $adb -s $AdbTarget shell appops set com.videon.player WRITE_SETTINGS allow 2>$null
& $adb -s $AdbTarget shell appops set com.videon.player MANAGE_EXTERNAL_STORAGE allow 2>$null

# Opcional: envia pasta de vídeos do notebook para /sdcard/Movies/VIDEON_TEST
if (-not [string]::IsNullOrWhiteSpace($PushVideosFolder) -and (Test-Path $PushVideosFolder)) {
    Write-Host "Enviando vídeos de teste de '$PushVideosFolder' para /sdcard/Movies/VIDEON_TEST..." -ForegroundColor Yellow
    & $adb -s $AdbTarget shell mkdir -p /sdcard/Movies/VIDEON_TEST
    & $adb -s $AdbTarget push "$PushVideosFolder\." /sdcard/Movies/VIDEON_TEST/ | Out-Host
}

# 4. Abre o VIDEON em paisagem e exibe uso real de RAM
Write-Host "[5/5] Abrindo VIDEON..." -ForegroundColor Green
& $adb -s $AdbTarget shell am start -n com.videon.player/com.autocine.player.MainActivity | Out-Host
Start-Sleep -Seconds 3

Write-Host "`n--- Consumo de Memória RAM (VIDEON) ---" -ForegroundColor Cyan
& $adb -s $AdbTarget shell dumpsys meminfo com.videon.player | Select-String -Pattern "TOTAL PSS|TOTAL RSS|Native Heap|Dalvik Heap" | Out-Host

Write-Host "`nPronto! Para acompanhar logs em tempo real, rode:" -ForegroundColor Green
Write-Host "  $adb -s $AdbTarget logcat -s VLC:W AndroidRuntime:E ActivityManager:I" -ForegroundColor White
