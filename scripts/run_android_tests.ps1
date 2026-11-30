$ErrorActionPreference = 'Stop'

function Resolve-Tool($name, $javaHomeSubpath) {
    if ($env:JAVA_HOME) {
        $cand = Join-Path $env:JAVA_HOME $javaHomeSubpath
        if (Test-Path $cand) { return $cand }
    }
    if (Test-Path '.venv\android-tools') {
        $found = Get-ChildItem '.venv\android-tools' -Filter $name -Recurse -File -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($found) { return $found.FullName }
    }
    $cmd = Get-Command $name -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    throw "Could not locate $name. Set JAVA_HOME or install JDK."
}

$javac = Resolve-Tool 'javac.exe' 'bin\javac.exe'
$java = Resolve-Tool 'java.exe' 'bin\java.exe'

$androidJarCandidates = @()
if ($env:ANDROID_HOME) { $androidJarCandidates += (Join-Path $env:ANDROID_HOME 'platforms\android-35\android.jar') }
if ($env:ANDROID_SDK_ROOT) { $androidJarCandidates += (Join-Path $env:ANDROID_SDK_ROOT 'platforms\android-35\android.jar') }
if ($env:LOCALAPPDATA) { $androidJarCandidates += (Join-Path $env:LOCALAPPDATA 'Android\Sdk\platforms\android-35\android.jar') }
$androidJar = $androidJarCandidates | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
if (-not $androidJar -and (Test-Path '.venv\android-tools')) {
    $androidJar = (Get-ChildItem '.venv\android-tools' -Filter 'android.jar' -Recurse -File -ErrorAction SilentlyContinue | Select-Object -First 1).FullName
}
if (-not $androidJar) { throw 'Could not locate android.jar (Platform 35).' }

$chaquopy = $null
if (Test-Path 'build\android') {
    $chaquopy = (Get-ChildItem 'build\android' -Filter 'chaquopy.jar' -Recurse -File -ErrorAction SilentlyContinue | Select-Object -First 1).FullName
}
if (-not $chaquopy -and (Test-Path (Join-Path $env:TEMP 'songsync-test-stage'))) {
    $chaquopy = (Get-ChildItem (Join-Path $env:TEMP 'songsync-test-stage') -Filter 'chaquopy.jar' -Recurse -File -ErrorAction SilentlyContinue | Select-Object -First 1).FullName
}
if (-not $chaquopy) { throw 'Could not locate chaquopy.jar. Run android/build.ps1 first.' }

$outDir = Join-Path $env:TEMP 'songsync-test-classes'
if (Test-Path $outDir) { Remove-Item $outDir -Recurse -Force }
New-Item -ItemType Directory -Force $outDir | Out-Null
$srcs = @((Get-ChildItem android\src -Recurse -Filter '*.java' -File).FullName) + @((Get-ChildItem android\test -Recurse -Filter '*.java' -File).FullName)
& $javac --release 8 -encoding UTF-8 -classpath "$androidJar;$chaquopy" -d $outDir @srcs
if ($LASTEXITCODE -ne 0) { throw "javac failed" }
$tests = Get-ChildItem android\test\org\songsync\mobile\*Test.java -File | Sort-Object Name
$passed = 0
foreach ($t in $tests) {
    $cls = 'org.songsync.mobile.' + $t.BaseName
    & $java -ea -cp "$outDir;$androidJar;$chaquopy" $cls
    if ($LASTEXITCODE -ne 0) { throw "Test failed: $cls" }
    $passed++
}
Write-Host "ALL $passed ANDROID JVM TESTS PASSED"
