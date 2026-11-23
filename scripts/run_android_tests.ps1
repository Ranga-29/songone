$ErrorActionPreference='Stop'
$javac = (Get-ChildItem .venv\android-tools -Filter javac.exe -Recurse -File | Select-Object -First 1).FullName
$java = (Get-ChildItem .venv\android-tools -Filter java.exe -Recurse -File | Select-Object -First 1).FullName
$androidJar = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platforms\android-35\android.jar'
if (-not (Test-Path $androidJar)) { $androidJar = (Get-ChildItem .venv\android-tools -Filter android.jar -Recurse -File | Select-Object -First 1).FullName }
$chaquopy = (Get-ChildItem build\android -Filter chaquopy.jar -Recurse -File -ErrorAction SilentlyContinue | Select-Object -First 1).FullName
if (-not $chaquopy) { $chaquopy = (Get-ChildItem $env:TEMP\songsync-test-stage -Filter chaquopy.jar -Recurse -File | Select-Object -First 1).FullName }
$onnxJar = ".venv\android-onnx\onnxruntime.jar"
$outDir = Join-Path $env:TEMP 'songsync-test-classes'
if (Test-Path $outDir) { Remove-Item $outDir -Recurse -Force }
New-Item -ItemType Directory -Force $outDir | Out-Null
$srcs = @((Get-ChildItem android\src -Recurse -Filter '*.java' -File).FullName) + @((Get-ChildItem android\test -Recurse -Filter '*.java' -File).FullName)
& $javac --release 8 -encoding UTF-8 -classpath "$androidJar;$chaquopy;$onnxJar" -d $outDir @srcs
if ($LASTEXITCODE -ne 0) { throw "javac failed" }
$tests = Get-ChildItem android\test\org\songsync\mobile\*Test.java -File | Sort-Object Name
$passed = 0
foreach ($t in $tests) {
    $cls = 'org.songsync.mobile.' + $t.BaseName
    & $java -ea -cp "$outDir;$androidJar;$chaquopy;$onnxJar" $cls
    if ($LASTEXITCODE -ne 0) { throw "Test failed: $cls" }
    $passed++
}
Write-Host "ALL $passed ANDROID JVM TESTS PASSED"
