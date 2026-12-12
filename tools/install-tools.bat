@echo off
setlocal EnableExtensions DisableDelayedExpansion
chcp 65001 >nul
title Loxis - Android platform tools
set "LOXIS_TOOL_DIR=%~dp0"
set "ADB_EXE=%~dp0platform-tools\adb.exe"

if exist "%ADB_EXE%" goto ready
for %%A in (adb.exe) do if not "%%~$PATH:A"=="" set "ADB_EXE=%%~$PATH:A"
if exist "%ADB_EXE%" goto ready

echo Downloading Android platform tools from Google...
powershell -NoProfile -Command ^
    "$ErrorActionPreference = 'Stop';" ^
    "[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12;" ^
    "$archive = Join-Path $env:LOXIS_TOOL_DIR ('platform-tools-' + [Guid]::NewGuid().ToString('N') + '.zip');" ^
    "try { Invoke-WebRequest -UseBasicParsing -Uri 'https://dl.google.com/android/repository/platform-tools-latest-windows.zip' -OutFile $archive; Expand-Archive -LiteralPath $archive -DestinationPath $env:LOXIS_TOOL_DIR -Force }" ^
    "finally { if (Test-Path -LiteralPath $archive) { Remove-Item -LiteralPath $archive } }"
if errorlevel 1 goto failed
if not exist "%ADB_EXE%" goto failed

:ready
"%ADB_EXE%" version
if errorlevel 1 goto failed
echo Android platform tools are ready.
if /i not "%~1"=="--nopause" pause
exit /b 0

:failed
echo Could not prepare Android platform tools.
echo Download the Windows ZIP from https://developer.android.com/tools/releases/platform-tools
echo Extract it so that platform-tools\adb.exe is beside this script inside the platform-tools folder.
if /i not "%~1"=="--nopause" pause
exit /b 1
