@echo off
rem Starts benchlink-android-setup.ps1 without changing PowerShell's execution policy.
rem   benchlink-android-setup.cmd -Serial 192.0.2.10:5555 benchlink-<id>.toml
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0benchlink-android-setup.ps1" %*
set RC=%ERRORLEVEL%
rem double-clicked (no arguments): keep the window open so the message can be read
if "%~1"=="" pause
exit /b %RC%
