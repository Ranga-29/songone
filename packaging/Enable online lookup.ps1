$ErrorActionPreference = 'Stop'
$songSyncPython = Join-Path $env:APPDATA 'song-sync/online-python'
py -3 -m venv $songSyncPython
if ($LASTEXITCODE -ne 0) { throw 'Install Python 3.11 or newer and run this setup again.' }
& (Join-Path $songSyncPython 'Scripts/python.exe') -m pip install 'shazamio==0.9.0'
if ($LASTEXITCODE -ne 0) { throw 'Could not install ShazamIO.' }
Write-Host 'Ready. Open song-sync, go to Sources, and enable online lookup.'
