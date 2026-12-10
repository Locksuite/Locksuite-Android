param(
    [string]$VersionName,
    [switch]$SkipTests,
    [switch]$SkipBackup
)

$ErrorActionPreference = "Stop"

# Rutas de archivos
$projectRoot = Get-Location
$gradleFile = Join-Path $projectRoot "app/build.gradle.kts"
$versionJsonFile = Join-Path $projectRoot "admin-backend/public/version.json"
$serviceAccountKey = Join-Path $projectRoot "admin-backend\locksuite-nueva-firebase-adminsdk-fbsvc-dac7996bff.json"

function Invoke-NativeChecked {
    param(
        [string]$Description,
        [scriptblock]$Command
    )
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        & $Command
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
    }
    if ($code -ne 0) {
        throw "Fallo '$Description' (codigo de salida: $code)."
    }
}

Write-Host "=== Iniciando automatizacion de despliegue para Lock Suite ===" -ForegroundColor Cyan

# 1. Leer version actual
if (-not (Test-Path $gradleFile)) {
    Write-Error "No se encontro app/build.gradle.kts. Asegurate de estar en la raiz del proyecto."
}

$gradleContent = Get-Content $gradleFile -Raw
$versionCodeMatch = [regex]::Match($gradleContent, 'versionCode\s*=\s*(\d+)')
$versionNameMatch = [regex]::Match($gradleContent, 'versionName\s*=\s*"([^"]+)"')

if (-not $versionCodeMatch.Success -or -not $versionNameMatch.Success) {
    Write-Error "No se pudo extraer la version actual de build.gradle.kts."
}

$currentCode = [int]$versionCodeMatch.Groups[1].Value
$currentName = $versionNameMatch.Groups[1].Value
$newCode = $currentCode + 1

if ([string]::IsNullOrEmpty($VersionName)) {
    # Autoincrementar patch version (ej: 0.4.8 -> 0.4.9)
    $parts = $currentName.Split('.')
    if ($parts.Length -eq 3) {
        $patch = [int]$parts[2] + 1
        $VersionName = "$($parts[0]).$($parts[1]).$patch"
    } else {
        $VersionName = "$currentName.1"
    }
}

Write-Host "Version actual: $currentName (Codigo: $currentCode)"
Write-Host "Nueva version a aplicar: $VersionName (Codigo: $newCode)" -ForegroundColor Green

# 1b. Verificaciones previas ANTES de tocar versionCode en build.gradle.kts
if (-not $SkipTests) {
    Write-Host "Ejecutando chequeos de sincronia, JS y pruebas unitarias..." -ForegroundColor Yellow
    $pyChecks = @(
        @("tools/check_command_sync.py"),
        @("tools/check_panel_commands.py"),
        @("tools/check_profile_sync.py"),
        @("tools/check_whitelist_sync.py"),
        @("tools/check_store_sync.py"),
        @("tools/check_diag_sync.py"),
        @("tools/gen_policies_js.py", "--check"),
        @("tools/gen_catalog_js.py", "--check"),
        @("tools/gen_default_whitelist_js.py", "--check")
    )
    foreach ($argsList in $pyChecks) {
        $scriptPath = $argsList[0]
        if (Test-Path $scriptPath) {
            Invoke-NativeChecked "Python check $($argsList -join ' ')" { python @argsList }
        }
    }

    $jsChecks = @(
        "admin-backend/functions/index.js",
        "admin-backend/functions/usage_limits.js",
        "admin-backend/public/app.js",
        "admin-backend/public/usage_limits.js",
        "admin-backend/public/celular.js",
        "admin-backend/public/comun.js"
    )
    foreach ($jsFile in $jsChecks) {
        if (Test-Path $jsFile) {
            Invoke-NativeChecked "node --check $jsFile" { node --check $jsFile }
        }
    }

    Invoke-NativeChecked "Gradle :app:testDebugUnitTest" { cmd.exe /c .\gradlew.bat :app:testDebugUnitTest --no-daemon }
    Write-Host "Pruebas unitarias y chequeos de sincronia OK." -ForegroundColor Green
}

# 2. Actualizar build.gradle.kts (recien despues de pasar las pruebas)
$gradleContent = $gradleContent -replace 'versionCode\s*=\s*\d+', "versionCode = $newCode"
$gradleContent = $gradleContent -replace 'versionName\s*=\s*"[^"]+"', "versionName = `"$VersionName`""
[System.IO.File]::WriteAllText($gradleFile, $gradleContent, [System.Text.UTF8Encoding]::new($false))

# 3. Compilar APK limpiando cache previamente (antes de actualizar version.json para calcular sha256)
Write-Host "Compilando release APK (clean + assembleRelease)..." -ForegroundColor Yellow
Invoke-NativeChecked "Gradle clean assembleRelease" { cmd.exe /c .\gradlew.bat clean assembleRelease --no-daemon }

# 4. Copiar APKs y calcular SHA-256 oficial para verificacion OTA
$apkSource = Join-Path $projectRoot "app/build/outputs/apk/release/app-release.apk"
$apkDest1 = Join-Path $projectRoot "admin-backend/public/locksuite-latest.apk"
$apkDest2 = Join-Path $projectRoot "admin-backend/public/LockSuite_MDM.apk"
$apkDest3 = Join-Path $projectRoot "admin-backend/public/installer/apk/normal.apk"
$adminApkSource = Join-Path $projectRoot "admin-app/build/outputs/apk/release/admin-app-release.apk"
$adminApkDest = Join-Path $projectRoot "admin-backend/public/LockSuite_Admin.apk"

if (Test-Path $apkSource) {
    Copy-Item $apkSource $apkDest1 -Force
    Copy-Item $apkSource $apkDest2 -Force
    if (Test-Path (Split-Path $apkDest3)) { Copy-Item $apkSource $apkDest3 -Force }
    if (Test-Path $adminApkSource) { Copy-Item $adminApkSource $adminApkDest -Force }
    $apkSha256 = (Get-FileHash $apkDest1 -Algorithm SHA256).Hash.ToLower()
    Write-Host "APKs copiadas con exito a public/ y public/installer/apk/. SHA-256: $apkSha256" -ForegroundColor Green
} else {
    Write-Error "No se encontro el APK compilado en $apkSource"
}

# 5. Actualizar version.json con version y sha256 verificable (UTF-8 sin BOM)
if (Test-Path $versionJsonFile) {
    $timestamp = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    $jsonContent = Get-Content $versionJsonFile -Raw | ConvertFrom-Json
    $jsonContent.versionCode = $newCode
    $jsonContent.versionName = $VersionName
    $jsonContent.updatedAt = $timestamp
    if ($jsonContent.PSObject.Properties.Name -contains "sha256") {
        $jsonContent.sha256 = $apkSha256
    } else {
        $jsonContent | Add-Member -NotePropertyName "sha256" -NotePropertyValue $apkSha256
    }
    $jsonContent.url = "https://ota.locksuite.download/locksuite-latest.apk"
    $jsonContent.installerBat = "https://ota.locksuite.download/instalar_locksuite.bat"
    $fallbackApks = @(
        "https://locksuite-nueva.web.app/locksuite-latest.apk",
        "https://locksuite-nueva.firebaseapp.com/locksuite-latest.apk"
    )
    if ($jsonContent.PSObject.Properties.Name -contains "fallbackUrls") {
        $jsonContent.fallbackUrls = $fallbackApks
    } else {
        $jsonContent | Add-Member -NotePropertyName "fallbackUrls" -NotePropertyValue $fallbackApks
    }
    $jsonText = $jsonContent | ConvertTo-Json -Depth 10
    [System.IO.File]::WriteAllText($versionJsonFile, $jsonText, [System.Text.UTF8Encoding]::new($false))
    Write-Host "version.json actualizado con sha256." -ForegroundColor Green
} else {
    Write-Warning "No se encontro version.json para actualizar."
}

# 5b. Sincronizar espejo OTA publico en Cloudflare R2 ANTES que Hosting (para que version.json ya apunte a APK vivo en ota.locksuite.download)
$otaR2Ok = $false
if (Test-Path "tools/sync_ota_r2.py") {
    Write-Host "Sincronizando OTA publico en Cloudflare R2 (ota.locksuite.download)..." -ForegroundColor Yellow
    try {
        Invoke-NativeChecked "sync_ota_r2.py" { python tools/sync_ota_r2.py --verify-https }
        $otaR2Ok = $true
    } catch {
        Write-Warning "Fallo la sincronizacion de ota.locksuite.download (R2): $_. El fallback en Firebase seguira operando."
    }
}

# 6. Desplegar en Firebase
Write-Host "Desplegando en Firebase..." -ForegroundColor Yellow
if (-not (Test-Path $serviceAccountKey)) {
    Write-Error "No se encontro la credencial de Firebase en $serviceAccountKey"
}

$env:GOOGLE_APPLICATION_CREDENTIALS = $serviceAccountKey
$env:FUNCTIONS_DISCOVERY_TIMEOUT = "120"
$functionsOk = $false
Push-Location (Join-Path $projectRoot "admin-backend")
try {
    # IMPORTANTE: Desplegar Hosting y Database primero. Si las Funciones fallan
    # (ej: error 409 por bloqueo de cola en Google Cloud), Hosting (version.json y APK)
    # DEBE quedar publicado de todas formas para no trabar la auto-actualizacion OTA de los celulares.
    Write-Host "Desplegando Hosting y Database..." -ForegroundColor Yellow
    Invoke-NativeChecked "firebase deploy --only hosting,database" { cmd.exe /c firebase deploy --only hosting,database }
    Write-Host "Hosting y Database desplegados con exito." -ForegroundColor Green

    # Luego desplegar funciones de forma independiente
    try {
        Write-Host "Desplegando Cloud Functions..." -ForegroundColor Yellow
        Invoke-NativeChecked "firebase deploy --only functions" { cmd.exe /c firebase deploy --only functions }
        $functionsOk = $true
        Write-Host "Cloud Functions desplegadas con exito." -ForegroundColor Green
    } catch {
        Write-Warning "Fallo el despliegue de Cloud Functions: $_. Hosting y Database ya estan live."
    }
} finally {
    Pop-Location
}

# 6c. Sincronizar panel web completo e instalador en Cloudflare R2 (panel.locksuite.download)
$panelR2Ok = $false
if (Test-Path "tools/sync_panel_r2.py") {
    Write-Host "Sincronizando panel web e instalador en Cloudflare R2 (panel.locksuite.download)..." -ForegroundColor Yellow
    try {
        Invoke-NativeChecked "sync_panel_r2.py" { python tools/sync_panel_r2.py --prune --verify-https }
        $panelR2Ok = $true
    } catch {
        Write-Warning "Fallo la sincronizacion de panel.locksuite.download (R2): $_. Firebase sigue publicado."
    }
}

# 6d. Espejar binarios activos aurora/ en Cloudflare R2 (store.locksuite.download) y podar obsoletos
$storeR2Ok = $false
if (Test-Path "tools/sync_store_r2.py") {
    Write-Host "Sincronizando Tienda Aurora en Cloudflare R2 (store.locksuite.download)..." -ForegroundColor Yellow
    try {
        Invoke-NativeChecked "sync_store_r2.py" { python tools/sync_store_r2.py --prune }
        $storeR2Ok = $true
    } catch {
        Write-Warning "Fallo la sincronizacion de store.locksuite.download (R2): $_. GCS seguira operando."
    }
}

# 7. Commit, tag y push doble (GitHub + GitLab)
$releaseTag = "v$VersionName"
$githubOk = $false
$gitlabOk = $false

Write-Host "Confirmando cambios en Git ($releaseTag)..." -ForegroundColor Yellow
Invoke-NativeChecked "git add ." { git add . }
$prevEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
git diff --cached --quiet
$hasStaged = ($LASTEXITCODE -ne 0)
$ErrorActionPreference = $prevEap

if ($hasStaged) {
    Invoke-NativeChecked "git commit" { git commit -m "Actualizacion automatica a version $VersionName (Codigo $newCode)" }
}
Invoke-NativeChecked "git tag" { git tag -f $releaseTag }

Write-Host "Subiendo cambios a GitHub (origin)..." -ForegroundColor Yellow
Invoke-NativeChecked "git push origin main" { git push -u origin main }
Invoke-NativeChecked "git push origin tag $releaseTag" { git push -f origin $releaseTag }
$githubOk = $true

if (git remote | Select-String -Quiet "^gitlab$") {
    Write-Host "Subiendo espejo a GitLab (gitlab)..." -ForegroundColor Yellow
    try {
        Invoke-NativeChecked "git push gitlab main" { git push -u gitlab main }
        Invoke-NativeChecked "git push gitlab tag $releaseTag" { git push -f gitlab $releaseTag }
        $gitlabOk = $true
        Write-Host "Espejo en GitLab actualizado con exito." -ForegroundColor Green
    } catch {
        Write-Warning "No se pudo subir a GitLab: $_. GitHub y Firebase si quedaron actualizados."
    }
}

# 8. Respaldo automatico (RTDB cifrada + codigo fuente + secretos cifrados + assets -> local y Cloudflare R2)
$backupOk = $false
if (-not $SkipBackup -and (Test-Path "tools/backup_locksuite.py")) {
    Write-Host "Ejecutando respaldo automatico (local + Cloudflare R2)..." -ForegroundColor Yellow
    try {
        Invoke-NativeChecked "backup_locksuite.py" { python tools/backup_locksuite.py }
        $backupOk = $true
    } catch {
        Write-Warning "Fallo el respaldo automatico: $_"
    }
} elseif ($SkipBackup) {
    Write-Warning "Respaldo omitido por parametro -SkipBackup."
}

Write-Host ""
Write-Host "================ RESUMEN DEL DESPLIEGUE ($VersionName / $newCode) ================" -ForegroundColor Cyan
Write-Host ("  Firebase Hosting/DB : OK") -ForegroundColor Green
Write-Host ("  Firebase Functions  : " + $(if ($functionsOk) { "OK" } else { "CON ADVERTENCIA (ver arriba)" })) -ForegroundColor $(if ($functionsOk) { "Green" } else { "Yellow" })
Write-Host ("  Cloudflare OTA R2   : " + $(if ($otaR2Ok) { "OK (ota.locksuite.download)" } else { "ADVERTENCIA - revisar" })) -ForegroundColor $(if ($otaR2Ok) { "Green" } else { "Yellow" })
Write-Host ("  Cloudflare Panel R2 : " + $(if ($panelR2Ok) { "OK (panel.locksuite.download)" } else { "ADVERTENCIA - revisar" })) -ForegroundColor $(if ($panelR2Ok) { "Green" } else { "Yellow" })
Write-Host ("  Cloudflare Store R2 : " + $(if ($storeR2Ok) { "OK (store.locksuite.download)" } else { "ADVERTENCIA - revisar" })) -ForegroundColor $(if ($storeR2Ok) { "Green" } else { "Yellow" })
Write-Host ("  GitHub (origin)     : " + $(if ($githubOk) { "OK (main + $releaseTag)" } else { "FALLA" })) -ForegroundColor $(if ($githubOk) { "Green" } else { "Red" })
Write-Host ("  GitLab (gitlab)     : " + $(if ($gitlabOk) { "OK (main + $releaseTag)" } else { "ADVERTENCIA - revisar" })) -ForegroundColor $(if ($gitlabOk) { "Green" } else { "Yellow" })
Write-Host ("  Respaldo R2 + Local : " + $(if ($backupOk) { "OK" } else { "ADVERTENCIA - revisar" })) -ForegroundColor $(if ($backupOk) { "Green" } else { "Yellow" })
Write-Host "========================================================================" -ForegroundColor Cyan
