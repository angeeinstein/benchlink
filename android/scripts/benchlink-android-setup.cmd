@echo off
rem Starts benchlink-android-setup.ps1 without changing PowerShell's execution policy. Double-click it, or:
rem   benchlink-android-setup.cmd -Serial 192.0.2.10 "PAIRING-LINK"
rem Without the .ps1 next to it, it gets the current one.
setlocal
set "GET="
set "PS1=%~dp0benchlink-android-setup.ps1"
if not exist "%PS1%" set "GET=1"
if defined GET set "PS1=%TEMP%\benchlink-android-setup.ps1"
if defined GET del "%PS1%" 2>nul
if defined GET echo Getting the current setup script...
if defined GET powershell.exe -NoProfile -ExecutionPolicy Bypass -Command "$ProgressPreference='SilentlyContinue'; [Net.ServicePointManager]::SecurityProtocol='Tls12'; Invoke-WebRequest -UseBasicParsing -OutFile $env:PS1 https://github.com/angeeinstein/benchlink/releases/download/android-latest/benchlink-android-setup.ps1"
if defined GET if errorlevel 1 del "%PS1%" 2>nul
if exist "%PS1%" powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %*
set RC=%ERRORLEVEL%
if not exist "%PS1%" set RC=1
if not exist "%PS1%" echo Could not get the setup script. Is this computer online?
rem double-clicked (no arguments): keep the window open so the message can be read
if "%~1"=="" pause
exit /b %RC%
