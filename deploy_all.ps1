param(
    [string]$VersionName,
    [ValidateSet("beta", "stable")]
    [string]$Channel = "beta",
    [switch]$PromoteBeta,
    [string]$ExpectedVersion,
    [switch]$SkipTests,
    [switch]$SkipBackup
)

$ErrorActionPreference = "Stop"

# Rutas de archivos
$projectRoot = Get-Location
$gradleFile = Join-Path $projectRoot "app/build.gradle.kts"
$versionJsonFile = Join-Path $projectRoot "admin-backend/public/version.json"
$versionBetaJsonFile = Join-Path $projectRoot "admin-backend/public/version-beta.json"
$betaApkFile = Join-Path $projectRoot "admin-backend/public/locksuite-beta.apk"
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

function Write-StableVersionJson {
    param(
        [int]$Code,
        [string]$Name,
        [string]$Sha256
    )
    $timestamp = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    if (Test-Path $versionJsonFile) {
        $jsonContent = Get-Content $versionJsonFile -Raw | ConvertFrom-Json
    } else {
        $jsonContent = [PSCustomObject]@{}
    }
    $fallbackApks = @(
        "https://locksuite-nueva.web.app/locksuite-latest.apk",
        "https://locksuite-nueva.firebaseapp.com/locksuite-latest.apk"
    )
    $props = [ordered]@{
        versionCode = $Code
        versionName = $Name
        url = "https://ota.locksuite.download/locksuite-latest.apk"
        fallbackUrls = $fallbackApks
        updatedAt = $timestamp
        installerBat = "https://ota.locksuite.download/instalar_locksuite.bat"
        sha256 = $Sha256
    }
    $jsonText = ([PSCustomObject]$props) | ConvertTo-Json -Depth 10
    [System.IO.File]::WriteAllText($versionJsonFile, $jsonText, [System.Text.UTF8Encoding]::new($false))
}

# ─────────────────────────────────────────────────────────────
# MODO PROMOCIÓN: BETA -> ESTABLE (sin recompilar)
# ─────────────────────────────────────────────────────────────
if ($PromoteBeta) {
    Write-Host "=== Promoviendo LockSuite BETA -> ESTABLE ===" -ForegroundColor Cyan
    if (-not (Test-Path $versionBetaJsonFile)) {
        Write-Error "No existe $versionBetaJsonFile. Publica primero una Beta."
    }
    if (-not (Test-Path $betaApkFile)) {
        Write-Error "No existe $betaApkFile. Publica primero una Beta."
    }
    $betaJson = Get-Content $versionBetaJsonFile -Raw | ConvertFrom-Json
    $betaCode = [int]$betaJson.versionCode
    $betaName = [string]$betaJson.versionName
    $expectedSha = ([string]$betaJson.sha256).ToLower()
    if (-not [string]::IsNullOrEmpty($ExpectedVersion) -and $betaName -ne $ExpectedVersion) {
        Write-Error "La Beta actual es '$betaName', no coincide con -ExpectedVersion '$ExpectedVersion'."
    }
    $actualSha = (Get-FileHash $betaApkFile -Algorithm SHA256).Hash.ToLower()
    if (-not [string]::IsNullOrEmpty($expectedSha) -and $actualSha -ne $expectedSha) {
        Write-Error "SHA-256 de locksuite-beta.apk ($actualSha) no coincide con version-beta.json ($expectedSha)."
    }

    $apkDest1 = Join-Path $projectRoot "admin-backend/public/locksuite-latest.apk"
    $apkDest2 = Join-Path $projectRoot "admin-backend/public/LockSuite_MDM.apk"
    $apkDest3 = Join-Path $projectRoot "admin-backend/public/installer/apk/normal.apk"
    Copy-Item $betaApkFile $apkDest1 -Force
    Copy-Item $betaApkFile $apkDest2 -Force
    if (Test-Path (Split-Path $apkDest3)) { Copy-Item $betaApkFile $apkDest3 -Force }
    Write-StableVersionJson -Code $betaCode -Name $betaName -Sha256 $actualSha
    Write-Host "Promovido localmente: $betaName (Codigo $betaCode) SHA-256: $actualSha" -ForegroundColor Green

    $otaR2Ok = $false
    if (Test-Path "tools/sync_ota_r2.py") {
        try {
            Invoke-NativeChecked "sync_ota_r2.py" { python tools/sync_ota_r2.py --verify-https }
            $otaR2Ok = $true
        } catch {
            Write-Warning "Fallo sync_ota_r2.py: $_"
        }
    }

    if (-not (Test-Path $serviceAccountKey)) {
        Write-Error "No se encontro la credencial de Firebase en $serviceAccountKey"
    }
    $env:GOOGLE_APPLICATION_CREDENTIALS = $serviceAccountKey
    Push-Location (Join-Path $projectRoot "admin-backend")
    try {
        Invoke-NativeChecked "firebase deploy --only hosting" { cmd.exe /c firebase deploy --only hosting }
    } finally {
        Pop-Location
    }

    $panelR2Ok = $false
    if (Test-Path "tools/sync_panel_r2.py") {
        try {
            Invoke-NativeChecked "sync_panel_r2.py" { python tools/sync_panel_r2.py --prune --verify-https }
            $panelR2Ok = $true
        } catch {
            Write-Warning "Fallo sync_panel_r2.py: $_"
        }
    }

    $releaseTag = "v$betaName"
    Invoke-NativeChecked "git add ." { git add . }
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    git diff --cached --quiet
    $hasStaged = ($LASTEXITCODE -ne 0)
    $ErrorActionPreference = $prevEap
    if ($hasStaged) {
        Invoke-NativeChecked "git commit" { git commit -m "Promocion a estable: version $betaName (Codigo $betaCode)" }
    }
    Invoke-NativeChecked "git tag" { git tag -f $releaseTag }
    Invoke-NativeChecked "git push origin main" { git push -u origin main }
    Invoke-NativeChecked "git push origin tag $releaseTag" { git push -f origin $releaseTag }
    $gitlabOk = $false
    if (git remote | Select-String -Quiet "^gitlab$") {
        try {
            Invoke-NativeChecked "git push gitlab main" { git push -u gitlab main }
            Invoke-NativeChecked "git push gitlab tag $releaseTag" { git push -f gitlab $releaseTag }
            $gitlabOk = $true
        } catch {
            Write-Warning "No se pudo subir a GitLab: $_"
        }
    }

    $backupOk = $false
    if (-not $SkipBackup -and (Test-Path "tools/backup_locksuite.py")) {
        try {
            Invoke-NativeChecked "backup_locksuite.py" { python tools/backup_locksuite.py }
            $backupOk = $true
        } catch {
            Write-Warning "Fallo el respaldo automatico: $_"
        }
    }

    Write-Host ""
    Write-Host "================ PROMOCION A ESTABLE ($betaName / $betaCode) ================" -ForegroundColor Cyan
    Write-Host ("  Firebase Hosting    : OK (version.json = $betaName / $betaCode)") -ForegroundColor Green
    Write-Host ("  Cloudflare OTA R2   : " + $(if ($otaR2Ok) { "OK (ota.locksuite.download)" } else { "ADVERTENCIA" })) -ForegroundColor $(if ($otaR2Ok) { "Green" } else { "Yellow" })
    Write-Host ("  Cloudflare Panel R2 : " + $(if ($panelR2Ok) { "OK (panel.locksuite.download)" } else { "ADVERTENCIA" })) -ForegroundColor $(if ($panelR2Ok) { "Green" } else { "Yellow" })
    Write-Host ("  GitHub (origin)     : OK ($releaseTag)") -ForegroundColor Green
    Write-Host ("  GitLab (gitlab)     : " + $(if ($gitlabOk) { "OK ($releaseTag)" } else { "ADVERTENCIA" })) -ForegroundColor $(if ($gitlabOk) { "Green" } else { "Yellow" })
    Write-Host ("  Respaldo R2 + Local : " + $(if ($backupOk) { "OK" } else { "ADVERTENCIA" })) -ForegroundColor $(if ($backupOk) { "Green" } else { "Yellow" })
    Write-Host "============================================================================" -ForegroundColor Cyan
    exit 0
}

# ─────────────────────────────────────────────────────────────
# MODO COMPILACIÓN Y DESPLIEGUE (BETA por defecto)
# ─────────────────────────────────────────────────────────────
$isBeta = ($Channel -eq "beta")
Write-Host ("=== Iniciando automatizacion de despliegue para Lock Suite [CANAL: " + $Channel.ToUpper() + "] ===") -ForegroundColor Cyan

# 1. Leer version actual (maximo entre gradle, version.json y version-beta.json para evitar downgrades)
if (-not (Test-Path $gradleFile)) {
    Write-Error "No se encontro app/build.gradle.kts. Asegurate de estar en la raiz del proyecto."
}

$gradleContent = [System.IO.File]::ReadAllText($gradleFile, [System.Text.UTF8Encoding]::new($false))
$versionCodeMatch = [regex]::Match($gradleContent, 'versionCode\s*=\s*(\d+)')
$versionNameMatch = [regex]::Match($gradleContent, 'versionName\s*=\s*"([^"]+)"')

if (-not $versionCodeMatch.Success -or -not $versionNameMatch.Success) {
    Write-Error "No se pudo extraer la version actual de build.gradle.kts."
}

$currentCode = [int]$versionCodeMatch.Groups[1].Value
$currentName = $versionNameMatch.Groups[1].Value
$stableCode = if (Test-Path $versionJsonFile) { [int]((Get-Content $versionJsonFile -Raw | ConvertFrom-Json).versionCode) } else { 0 }
$betaCodeExisting = if (Test-Path $versionBetaJsonFile) { [int]((Get-Content $versionBetaJsonFile -Raw | ConvertFrom-Json).versionCode) } else { 0 }
$maxCode = [Math]::Max($currentCode, [Math]::Max($stableCode, $betaCodeExisting))
$newCode = $maxCode + 1

if ([string]::IsNullOrEmpty($VersionName)) {
    # Autoincrementar patch version (ej: 0.7.23 -> 0.7.24)
    $parts = $currentName.Split('.')
    if ($parts.Length -eq 3) {
        $patch = [int]$parts[2] + 1
        $VersionName = "$($parts[0]).$($parts[1]).$patch"
    } else {
        $VersionName = "$currentName.1"
    }
}

Write-Host "Version actual: $currentName (gradle=$currentCode, estable=$stableCode, beta=$betaCodeExisting)"
Write-Host ("Nueva version [$($Channel.ToUpper())]: $VersionName (Codigo: $newCode)") -ForegroundColor Green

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
        "admin-backend/public/comun.js",
        "tools/cloudflare/panel_worker.js"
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

# 3. Compilar APK limpiando cache previamente
Write-Host "Compilando release APK (clean + assembleRelease)..." -ForegroundColor Yellow
Invoke-NativeChecked "Gradle clean assembleRelease" { cmd.exe /c .\gradlew.bat clean assembleRelease --no-daemon }

# 4. Copiar APKs y calcular SHA-256 oficial segun el canal
$apkSource = Join-Path $projectRoot "app/build/outputs/apk/release/app-release.apk"
$adminApkSource = Join-Path $projectRoot "admin-app/build/outputs/apk/release/admin-app-release.apk"
$adminApkDest = Join-Path $projectRoot "admin-backend/public/LockSuite_Admin.apk"

if (-not (Test-Path $apkSource)) {
    Write-Error "No se encontro el APK compilado en $apkSource"
}
if (Test-Path $adminApkSource) { Copy-Item $adminApkSource $adminApkDest -Force }

if ($isBeta) {
    Copy-Item $apkSource $betaApkFile -Force
    $apkSha256 = (Get-FileHash $betaApkFile -Algorithm SHA256).Hash.ToLower()
    $timestamp = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    $betaProps = [ordered]@{
        versionCode = $newCode
        versionName = $VersionName
        channel = "beta"
        url = "https://ota.locksuite.download/locksuite-beta.apk"
        fallbackUrls = @(
            "https://locksuite-nueva.web.app/locksuite-beta.apk",
            "https://locksuite-nueva.firebaseapp.com/locksuite-beta.apk"
        )
        updatedAt = $timestamp
        sha256 = $apkSha256
    }
    [System.IO.File]::WriteAllText($versionBetaJsonFile, (([PSCustomObject]$betaProps) | ConvertTo-Json -Depth 10), [System.Text.UTF8Encoding]::new($false))
    Write-Host "BETA publicada localmente: locksuite-beta.apk + version-beta.json (estable NO tocado). SHA-256: $apkSha256" -ForegroundColor Green
} else {
    $apkDest1 = Join-Path $projectRoot "admin-backend/public/locksuite-latest.apk"
    $apkDest2 = Join-Path $projectRoot "admin-backend/public/LockSuite_MDM.apk"
    $apkDest3 = Join-Path $projectRoot "admin-backend/public/installer/apk/normal.apk"
    Copy-Item $apkSource $apkDest1 -Force
    Copy-Item $apkSource $apkDest2 -Force
    if (Test-Path (Split-Path $apkDest3)) { Copy-Item $apkSource $apkDest3 -Force }
    $apkSha256 = (Get-FileHash $apkDest1 -Algorithm SHA256).Hash.ToLower()
    Write-StableVersionJson -Code $newCode -Name $VersionName -Sha256 $apkSha256
    Write-Host "ESTABLE publicada localmente: locksuite-latest.apk + version.json. SHA-256: $apkSha256" -ForegroundColor Green
}

# 5a. Actualizar listas HaGeZi en Cloudflare R2 si tienen mas de 24h (best-effort)
$hageziR2Ok = $false
if (Test-Path "tools/sync_hagezi_r2.py") {
    Write-Host "Sincronizando listas HaGeZi en Cloudflare R2 (si vencieron 24h)..." -ForegroundColor Yellow
    try {
        Invoke-NativeChecked "sync_hagezi_r2.py" { python tools/sync_hagezi_r2.py --if-stale-hours 24 }
        $hageziR2Ok = $true
    } catch {
        Write-Warning "Fallo la sincronizacion de HaGeZi R2: $_."
    }
}

# 5b. Sincronizar espejo OTA publico en Cloudflare R2 ANTES que Hosting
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
    Write-Host "Desplegando Hosting y Database..." -ForegroundColor Yellow
    Invoke-NativeChecked "firebase deploy --only hosting,database" { cmd.exe /c firebase deploy --only hosting,database }
    Write-Host "Hosting y Database desplegados con exito." -ForegroundColor Green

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
$releaseTag = if ($isBeta) { "v$VersionName-beta" } else { "v$VersionName" }
$commitMsg = if ($isBeta) {
    "Actualizacion automatica BETA a version $VersionName (Codigo $newCode)"
} else {
    "Actualizacion automatica a version $VersionName (Codigo $newCode)"
}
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
    Invoke-NativeChecked "git commit" { git commit -m $commitMsg }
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
Write-Host ("================ RESUMEN DEL DESPLIEGUE [$($Channel.ToUpper())] ($VersionName / $newCode) ================") -ForegroundColor Cyan
Write-Host ("  Canal publicado     : " + $Channel.ToUpper() + $(if ($isBeta) { " (estable intacto en $stableCode)" } else { "" })) -ForegroundColor $(if ($isBeta) { "Yellow" } else { "Green" })
Write-Host ("  Firebase Hosting/DB : OK") -ForegroundColor Green
Write-Host ("  Firebase Functions  : " + $(if ($functionsOk) { "OK" } else { "CON ADVERTENCIA (ver arriba)" })) -ForegroundColor $(if ($functionsOk) { "Green" } else { "Yellow" })
Write-Host ("  Cloudflare HaGeZi   : " + $(if ($hageziR2Ok) { "OK (ota.locksuite.download/hagezi)" } else { "ADVERTENCIA - revisar" })) -ForegroundColor $(if ($hageziR2Ok) { "Green" } else { "Yellow" })
Write-Host ("  Cloudflare OTA R2   : " + $(if ($otaR2Ok) { "OK (ota.locksuite.download)" } else { "ADVERTENCIA - revisar" })) -ForegroundColor $(if ($otaR2Ok) { "Green" } else { "Yellow" })
Write-Host ("  Cloudflare Panel R2 : " + $(if ($panelR2Ok) { "OK (panel.locksuite.download)" } else { "ADVERTENCIA - revisar" })) -ForegroundColor $(if ($panelR2Ok) { "Green" } else { "Yellow" })
Write-Host ("  Cloudflare Store R2 : " + $(if ($storeR2Ok) { "OK (store.locksuite.download)" } else { "ADVERTENCIA - revisar" })) -ForegroundColor $(if ($storeR2Ok) { "Green" } else { "Yellow" })
Write-Host ("  GitHub (origin)     : " + $(if ($githubOk) { "OK (main + $releaseTag)" } else { "FALLA" })) -ForegroundColor $(if ($githubOk) { "Green" } else { "Red" })
Write-Host ("  GitLab (gitlab)     : " + $(if ($gitlabOk) { "OK (main + $releaseTag)" } else { "ADVERTENCIA - revisar" })) -ForegroundColor $(if ($gitlabOk) { "Green" } else { "Yellow" })
Write-Host ("  Respaldo R2 + Local : " + $(if ($backupOk) { "OK" } else { "ADVERTENCIA - revisar" })) -ForegroundColor $(if ($backupOk) { "Green" } else { "Yellow" })
if ($isBeta) {
    Write-Host ("  Para pasar a estable: .\deploy_all.ps1 -PromoteBeta -ExpectedVersion `"$VersionName`"") -ForegroundColor Cyan
}
Write-Host "==================================================================================" -ForegroundColor Cyan
