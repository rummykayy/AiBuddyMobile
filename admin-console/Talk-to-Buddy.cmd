@echo off
setlocal
set "ROBOT=buddy-esp32s3-01.local"
if not "%~1"=="" set "ROBOT=%~1"
set "TOOLS=%LOCALAPPDATA%\BuddyVoiceBench"
python "%~dp0voice_bench.py" "%ROBOT%" --llama "%TOOLS%\llama\llama-completion.exe" --whisper "%TOOLS%\whisper"
if errorlevel 1 pause
