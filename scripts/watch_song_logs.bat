@echo off
cd /d "%~dp0\.."
echo Starting SongSync Song Log Watcher...
.venv\Scripts\python.exe scripts\watch_song_logs.py %*
pause
