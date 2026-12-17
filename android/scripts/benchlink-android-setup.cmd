@echo off
rem Starts benchlink-android-setup.ps1 without changing PowerShell's execution policy.
rem   benchlink-android-setup.cmd -Serial 192.0.2.10:5555 benchlink-<id>.toml
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0benchlink-android-setup.ps1" %*
exit /b %ERRORLEVEL%
