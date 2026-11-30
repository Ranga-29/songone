param(
    [string] $AndroidJar,
    [string] $BuildTools,
    [string] $Jdk,
    [string] $Python,
    [switch] $StreamingPreview,
    [switch] $StreamingQa
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$portable = Join-Path $root '.venv/android-tools'
if (-not $Python) {
    $Python = Join-Path $root '.venv/release-env/Scripts/python.exe'
    if (-not (Test-Path $Python)) {
        $Python = (Get-Command python.exe -ErrorAction Stop).Source
    }
}
if (-not $Jdk) {
    $Jdk = $env:JAVA_HOME
    if (-not $Jdk -and (Test-Path $portable)) {
        $java = Get-ChildItem $portable -Filter javac.exe -Recurse -File | Select-Object -First 1
        if ($java) { $Jdk = $java.Directory.Parent.FullName }
    }
}
if (-not $AndroidJar -or -not $BuildTools) {
    $sdk = $env:ANDROID_HOME
    if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
    if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
    if (-not $AndroidJar) { $AndroidJar = Join-Path $sdk 'platforms/android-35/android.jar' }
    if (-not $BuildTools) { $BuildTools = Join-Path $sdk 'build-tools/35.0.1' }
    if (-not (Test-Path $AndroidJar) -and (Test-Path $portable)) {
        $jar = Get-ChildItem $portable -Filter android.jar -Recurse -File | Select-Object -First 1
        if ($jar) { $AndroidJar = $jar.FullName }
    }
    if (-not (Test-Path $BuildTools) -and (Test-Path $portable)) {
        $aapt = Get-ChildItem $portable -Filter aapt2.exe -Recurse -File | Select-Object -First 1
        if ($aapt) { $BuildTools = $aapt.Directory.FullName }
    }
}
if (-not $Jdk -or -not (Test-Path (Join-Path $Jdk 'bin/javac.exe'))) {
    throw 'Set JAVA_HOME to a JDK or provide -Jdk.'
}
if (-not (Test-Path $AndroidJar) -or -not (Test-Path (Join-Path $BuildTools 'aapt2.exe'))) {
    throw 'Install Android SDK Platform 35 and Build-Tools 35.0.1 or provide -AndroidJar and -BuildTools.'
}

function Run-Native($program, [string[]] $arguments) {
    & $program @arguments
    if ($LASTEXITCODE -ne 0) { throw "Build command failed: $program ($LASTEXITCODE)" }
}

$build = Join-Path $root 'build/android'
$stage = Join-Path $build ([Guid]::NewGuid().ToString('N'))
$classes = Join-Path $stage 'classes'
$dex = Join-Path $stage 'dex'
$assets = Join-Path $stage 'assets'
$output = Join-Path $root 'dist/android'
New-Item -ItemType Directory -Force $classes, $dex, $assets, $output | Out-Null
Copy-Item (Join-Path $root 'LICENSE') (Join-Path $assets 'LICENSE.txt')
Copy-Item (Join-Path $PSScriptRoot 'notices') (Join-Path $assets 'notices') -Recurse
Run-Native $Python @((Join-Path $PSScriptRoot 'package_downloader.py'),
    (Join-Path $root '.venv/android-downloader'), '--stage', $stage)
$chaquopy = Join-Path $stage 'chaquopy.jar'
$compiled = Join-Path $stage 'manifest.apk'
$resources = Join-Path $stage 'resources.zip'
$packer = Join-Path $PSScriptRoot 'pack_apk.py'
$unsigned = Join-Path $stage 'unsigned.apk'
$aligned = Join-Path $stage 'aligned.apk'
$manifest = Join-Path $PSScriptRoot 'AndroidManifest.xml'
$apk = Join-Path $output 'song-sync-preview.apk'
if ($StreamingPreview -or $StreamingQa) {
    $apk = Join-Path $output $(if ($StreamingQa) { 'song-sync-streaming-qa.apk' } else { 'song-sync-streaming-preview.apk' })
    $previewManifest = Join-Path $stage 'AndroidManifest.xml'
    [xml] $preview = Get-Content -LiteralPath $manifest -Raw
    $androidNs = 'http://schemas.android.com/apk/res/android'
    $preview.manifest.SetAttribute('package', $(if ($StreamingQa) { 'org.songsync.mobile.streaming.qa' } else { 'org.songsync.mobile.streaming' }))
    $baseVersionName = $preview.manifest.GetAttribute('versionName', $androidNs)
    [void] $preview.manifest.SetAttribute('versionName', $androidNs, "$baseVersionName-streaming")
    [void] $preview.manifest.application.SetAttribute('label', $androidNs, $(if ($StreamingQa) { 'songone Streaming Test' } else { 'songone Streaming' }))
    [void] $preview.manifest.application.activity.SetAttribute('name', $androidNs, 'org.songsync.mobile.MainActivity')
    [void] $preview.manifest.application.service.SetAttribute('name', $androidNs, 'org.songsync.mobile.PlaybackKeepAliveService')
    $preview.Save($previewManifest)
    $manifest = $previewManifest
}
$sources = (Get-ChildItem (Join-Path $PSScriptRoot 'src') -Recurse -Filter '*.java' -File).FullName
$java = Join-Path $Jdk 'bin/java.exe'

Run-Native (Join-Path $Jdk 'bin/javac.exe') (@('--release', '8', '-encoding', 'UTF-8',
    '-classpath', "$AndroidJar;$chaquopy", '-d', $classes) + $sources)
$classFiles = (Get-ChildItem $classes -Filter '*.class' -Recurse -File).FullName
Run-Native $java (@('-cp', (Join-Path $BuildTools 'lib/d8.jar'), 'com.android.tools.r8.D8',
    '--lib', $AndroidJar, '--min-api', '26', '--output', $dex, $chaquopy) + $classFiles)
$aapt = Join-Path $BuildTools 'aapt2.exe'
Run-Native $aapt @('compile', '--dir', (Join-Path $PSScriptRoot 'res'), '-o', $resources)
Run-Native $aapt @('link', '-I', $AndroidJar,
    '--manifest', $manifest, '-o', $compiled, $resources)
Run-Native $Python @($packer, 'pack', $compiled, $stage, $unsigned)
Run-Native (Join-Path $BuildTools 'zipalign.exe') @('-P', '16', '-f', '4', $unsigned, $aligned)

$key = Join-Path $build 'preview.keystore'
if (-not (Test-Path $key)) {
    Run-Native (Join-Path $Jdk 'bin/keytool.exe') @('-genkeypair', '-keystore', $key,
        '-storepass', 'android', '-keypass', 'android', '-alias', 'preview', '-keyalg', 'RSA',
        '-keysize', '2048', '-validity', '3650', '-dname', 'CN=song-sync preview')
}
$signer = Join-Path $BuildTools 'lib/apksigner.jar'
Run-Native $java @('-jar', $signer, 'sign', '--ks', $key, '--ks-pass', 'pass:android',
    '--key-pass', 'pass:android', '--v4-signing-enabled', 'false', '--out', $apk, $aligned)
Run-Native $java @('-jar', $signer, 'verify', '--verbose', $apk)
Run-Native $Python @($packer, 'verify', $apk)
Run-Native (Join-Path $BuildTools 'aapt2.exe') @('dump', 'badging', $apk)
Write-Output $apk
