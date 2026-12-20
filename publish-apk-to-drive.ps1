# Copy the latest Ava Bedtime APK into Google Drive\apks.
# Keeps only the current versioned APK for this app (no zip/bin, no subfolders).
#
# SIGNING (see SIGNING.md): the release APK is signed with a real release key that lives
# outside the repo (~\.ava-release\signing.properties). Devices that already have Ava
# installed were signed with the old debug key, so this script re-signs the Gradle output
# with apksigner using a v3 key-rotation LINEAGE (debug key -> release key). Existing
# installs update in place (no uninstall); the debug key can never roll an install back.
# The script refuses to publish anything that is not signed by the release key.
#
# IMPORTANT: Do NOT unzip/rezip the APK. Re-packing with .NET ZipArchive compresses
# resources.arsc (DEFLATED). Working sideload APKs keep resources.arsc STORED;
# Package Installer / Files / Nearby Share often reject compressed resources.arsc.
# apksigner keeps the zip layout, and this script verifies that it did.
#
# Usage:
#   .\publish-apk-to-drive.ps1
#   .\publish-apk-to-drive.ps1 -Build     # runs unit tests + assembleRelease first

param(
    [switch]$Build
)

$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

$DriveApks = "G:\My Drive\apks"
$BuildDir = Join-Path $PSScriptRoot "app\build\outputs\apk\release"
$GradleApk = Join-Path $BuildDir "app-release.apk"
$SignedApk = Join-Path $BuildDir "AvaBedtime-signed.apk"
$GradleFile = Join-Path $PSScriptRoot "app\build.gradle.kts"
$Prefix = "AvaBedtime-"
$SecretsDir = Join-Path $env:USERPROFILE ".ava-release"

if (-not (Test-Path "G:\My Drive")) {
    throw "Google Drive not available at G:\My Drive"
}

New-Item -ItemType Directory -Force -Path $DriveApks | Out-Null

if ($Build) {
    $env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-21.0.12.8-hotspot"
    if (-not (Test-Path $env:JAVA_HOME)) {
        $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
    }
    & .\gradlew.bat :app:testDebugUnitTest :app:assembleRelease
    if ($LASTEXITCODE -ne 0) {
        throw "unit tests / assembleRelease failed"
    }
}

if (-not (Test-Path -LiteralPath $GradleApk)) {
    throw "APK not found: $GradleApk (build first with assembleRelease)"
}

$buildToolsDir = Get-ChildItem "$env:LOCALAPPDATA\Android\Sdk\build-tools" -Directory |
    Sort-Object Name -Descending |
    Select-Object -First 1 -ExpandProperty FullName
$apksigner = Join-Path $buildToolsDir "apksigner.bat"
$zipalign = Join-Path $buildToolsDir "zipalign.exe"
if (-not (Test-Path $apksigner)) { throw "apksigner not found under $buildToolsDir" }

function Test-ResourcesArscStored([string]$apkPath) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $z = [System.IO.Compression.ZipFile]::OpenRead($apkPath)
    try {
        $arsc = $z.Entries | Where-Object { $_.FullName -eq "resources.arsc" } | Select-Object -First 1
        if (-not $arsc) { throw "APK missing resources.arsc" }
        return ($arsc.CompressedLength -eq $arsc.Length)
    } finally {
        $z.Dispose()
    }
}

function Read-SigningProps {
    $path = if ($env:AVA_SIGNING_PROPERTIES) { $env:AVA_SIGNING_PROPERTIES } else { Join-Path $SecretsDir "signing.properties" }
    $p = @{}
    if (Test-Path -LiteralPath $path) {
        Get-Content -LiteralPath $path | ForEach-Object {
            if ($_ -match '^\s*([^#=\s]+)\s*=\s*(.*)$') { $p[$Matches[1]] = $Matches[2] }
        }
    }
    if ($env:AVA_RELEASE_STORE_FILE) { $p.storeFile = $env:AVA_RELEASE_STORE_FILE }
    if ($env:AVA_RELEASE_STORE_PASSWORD) { $p.storePassword = $env:AVA_RELEASE_STORE_PASSWORD }
    if ($env:AVA_RELEASE_KEY_ALIAS) { $p.keyAlias = $env:AVA_RELEASE_KEY_ALIAS }
    if ($env:AVA_RELEASE_KEY_PASSWORD) { $p.keyPassword = $env:AVA_RELEASE_KEY_PASSWORD }
    foreach ($k in "storeFile", "storePassword", "keyAlias", "keyPassword") {
        if (-not $p[$k]) { throw "Release signing property '$k' missing. See SIGNING.md." }
    }
    if (-not (Test-Path -LiteralPath $p.storeFile)) { throw "Release keystore not found: $($p.storeFile)" }
    return $p
}

# Pull SHA-256 digests out of apksigner output (tolerates the digest wrapping onto the next line).
function Get-CertDigests($output, [string]$label) {
    $text = ($output | ForEach-Object { "$_" }) -join "`n"
    return @([regex]::Matches($text, "$label\s*:\s*([0-9a-fA-F]{64})") | ForEach-Object { $_.Groups[1].Value.ToLower() })
}

# Run a native tool, capture stdout+stderr as strings, never let stderr abort the script.
function Invoke-Capture([string]$exe, [string[]]$arguments) {
    $old = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $out = & $exe @arguments 2>&1 | ForEach-Object { "$_" }
        return [pscustomobject]@{ Output = $out; Code = $LASTEXITCODE }
    } finally {
        $ErrorActionPreference = $old
    }
}

$props = Read-SigningProps
$env:AVA_PUBLISH_STOREPASS = $props.storePassword
$env:AVA_PUBLISH_KEYPASS = $props.keyPassword
try {
    # --- 1. lineage (old debug cert -> release cert). Public certs only; safe to regenerate.
    $lineage = Join-Path $SecretsDir "ava-signing-lineage.bin"
    if (-not (Test-Path -LiteralPath $lineage)) {
        $debugKs = if ($props.debugKeystore) { $props.debugKeystore } else { Join-Path $env:USERPROFILE ".android\debug.keystore" }
        if (-not (Test-Path -LiteralPath $debugKs)) {
            throw "No lineage file and no debug keystore ($debugKs) to build one from. Existing installs would need an uninstall."
        }
        Write-Host "Creating signing lineage (debug -> release) ..."
        & $apksigner rotate --out $lineage `
            --old-signer --ks $debugKs --ks-pass pass:android --ks-key-alias androiddebugkey --key-pass pass:android `
            --new-signer --ks $props.storeFile --ks-pass env:AVA_PUBLISH_STOREPASS --ks-key-alias $props.keyAlias --key-pass env:AVA_PUBLISH_KEYPASS
        if ($LASTEXITCODE -ne 0) { throw "apksigner rotate failed" }
    }

    # --- 2. re-sign: v3 only (minSdk 28), rotated key applies from API 28, lineage embedded.
    if (Test-Path -LiteralPath $SignedApk) { Remove-Item -LiteralPath $SignedApk -Force }
    & $apksigner sign --lineage $lineage --min-sdk-version 28 --rotation-min-sdk-version 28 `
        --v1-signing-enabled false --v2-signing-enabled false --v3-signing-enabled true `
        --ks $props.storeFile --ks-pass env:AVA_PUBLISH_STOREPASS --ks-key-alias $props.keyAlias --key-pass env:AVA_PUBLISH_KEYPASS `
        --in $GradleApk --out $SignedApk
    if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }
} finally {
    Remove-Item Env:AVA_PUBLISH_STOREPASS -ErrorAction SilentlyContinue
    Remove-Item Env:AVA_PUBLISH_KEYPASS -ErrorAction SilentlyContinue
}
$ApkSource = $SignedApk
$sigFile = "$SignedApk.idsig"
if (Test-Path -LiteralPath $sigFile) { Remove-Item -LiteralPath $sigFile -Force }

# --- 3. verify signer, lineage, and zip layout before anything is published.
Write-Host "=== apksigner verify ==="
$v = Invoke-Capture $apksigner @("verify", "-v", "--print-certs", "--min-sdk-version", "28", $ApkSource)
if ($v.Code -ne 0) { throw "apksigner verify failed:`n$($v.Output -join "`n")" }
$verifyText = $v.Output -join "`n"
if ($verifyText -notmatch "Verified using v3 scheme \(APK Signature Scheme v3\): true") {
    throw "APK is not v3-signed"
}
$signerDigests = @(Get-CertDigests $v.Output "Signer #1 certificate SHA-256 digest")
if ($signerDigests.Count -ne 1 -or $verifyText -notmatch "Number of signers: 1") {
    throw "Expected exactly one signer"
}
$signerDigest = $signerDigests[0]

$l = Invoke-Capture $apksigner @("lineage", "--in", $ApkSource, "--print-certs")
if ($l.Code -ne 0) { throw "could not read lineage from APK:`n$($l.Output -join "`n")" }
$lineageDigests = @(Get-CertDigests $l.Output "in lineage certificate SHA-256 digest")
if ($lineageDigests.Count -lt 2) {
    throw "Signing lineage missing from APK: existing installs would NOT update. Aborting."
}
if ($lineageDigests[-1] -ne $signerDigest) {
    throw "APK signer is not the newest lineage entry (release key). signer=[$signerDigest] lineage=[$($lineageDigests -join ', ')] Aborting."
}
$debugDigest = $lineageDigests[0]
if ($signerDigest -eq $debugDigest) { throw "APK is signed by the debug key. Aborting." }
if (($l.Output -join "`n") -match "Has rollback capability\s*:\s*true") {
    throw "Lineage allows rollback to the old key. Aborting."
}
if (($l.Output -join "`n") -notmatch "Has installed data capability\s*:\s*true") {
    throw "Old key lacks installed-data capability: updates would be refused. Aborting."
}
Write-Host "Signer (release): $signerDigest"
Write-Host "Lineage ancestor (old debug, update-only): $debugDigest"
Write-Host "Verified using v3 scheme: true; rollback to debug key: not allowed"

if (-not (Test-ResourcesArscStored $ApkSource)) {
    throw "resources.arsc is compressed (DEFLATED). Sideload install will fail. Do not re-zip the APK."
}
if (Test-Path $zipalign) {
    & $zipalign -c 4 $ApkSource
    if ($LASTEXITCODE -ne 0) { throw "zipalign check failed (APK not 4-byte aligned)" }
}

# --- 4. name by version and copy byte-for-byte to Drive.
$gradleText = Get-Content -LiteralPath $GradleFile -Raw
if ($gradleText -notmatch 'versionName\s*=\s*"([^"]+)"') {
    throw "Could not read versionName from app\build.gradle.kts"
}
$versionName = $Matches[1]
$code = if ($gradleText -match 'versionCode\s*=\s*(\d+)') { $Matches[1] } else { "0" }

$destName = "$Prefix$versionName($code).apk"
$destPath = Join-Path $DriveApks $destName

$removed = @()
Get-ChildItem -LiteralPath $DriveApks -Filter "AvaBedtime*" -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -ne $destName } |
    ForEach-Object {
        $removed += $_.Name
        Remove-Item -LiteralPath $_.FullName -Force
    }

# Byte-for-byte copy only - never modify zip structure.
Copy-Item -LiteralPath $ApkSource -Destination $destPath -Force

if (-not (Test-ResourcesArscStored $destPath)) {
    throw "Drive copy has compressed resources.arsc - aborting"
}
$srcHash = (Get-FileHash -LiteralPath $ApkSource -Algorithm SHA256).Hash
$dstHash = (Get-FileHash -LiteralPath $destPath -Algorithm SHA256).Hash
if ($srcHash -ne $dstHash) { throw "Drive copy hash differs from the verified APK" }

Write-Host "resources.arsc: STORED (ok for Package Installer)"
Write-Host "Drive apks (Ava release): $destPath"
Write-Host "SHA256: $dstHash"
if ($removed.Count -gt 0) {
    Write-Host "Removed older Ava files: $($removed -join ', ')"
}
