@echo off
rem Builds EulerNote.exe next to this file (close the window first). The work is in build.ps1.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0build.ps1"
exit /b %errorlevel%
