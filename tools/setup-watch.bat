@echo off
chcp 65001 >nul
setlocal EnableExtensions DisableDelayedExpansion
title Loxis — Watch Setup
set "toolsDir=%~dp0"
set "selfBat=%~f0"
set "LOXIS_SETUP_REV=11"
set "checkOnly="
set "repairOnly="
set "watchAddr="
set "noPause="
set "skipUpdateCheck="
if /i "%LOXIS_SKIP_UPDATE_CHECK%"=="1" set "skipUpdateCheck=1"

call :initUi

:args
if "%~1"=="" goto startUi
if /i "%~1"=="--help" goto help
if /i "%~1"=="-h" goto help
if /i "%~1"=="/?" goto help
if /i "%~1"=="--nopause" (
    set "noPause=1"
) else if /i "%~1"=="--repair" (
    set "repairOnly=1"
    set "skipUpdateCheck=1"
) else if /i "%~1"=="--check" (
    set "checkOnly=1"
    set "skipUpdateCheck=1"
) else if /i "%~1"=="--skip-update-check" (
    set "skipUpdateCheck=1"
) else (
    if defined watchAddr goto invalidArgs
    set "watchAddr=%~1"
)
shift
goto args

:startUi
call :banner
set "runId="
for /f "delims=" %%G in ('powershell.exe -NoProfile -Command "[guid]::NewGuid().ToString('N')"') do set "runId=%%G"
if not defined runId goto failed
if defined checkOnly if defined repairOnly goto invalidArgs
if defined checkOnly goto setup
if defined repairOnly goto setup
if exist "%toolsDir%Loxis-WearOS.apk" goto setup
echo   %M2%[R] Repair SysProxy%RST%  Runtime, BLE and Wear OS mode, no APK needed
echo   %DIM%[I] Install or update Loxis    [C] Cancel%RST%
choice /c RIC /n /m "  Choose [R]epair, [I]nstall or [C]ancel: "
if errorlevel 3 goto cancelled
if not errorlevel 1 goto cancelled
if not errorlevel 2 set "repairOnly=1"

:setup
if defined checkOnly (
    call :step "1/2" "Connection check only - no installation"
) else (
    if defined repairOnly (call :step "1/3" "Preparing ADB for SysProxy Repair") else call :step "1/5" "Preparing Tools and GitHub Releases"
)
set "adbPath=%toolsDir%platform-tools\adb.exe"
if exist "%adbPath%" goto checkTools
for %%A in (adb.exe) do set "adbPath=%%~$PATH:A"
if defined adbPath goto checkTools
set "adbPath=%toolsDir%platform-tools\adb.exe"
echo   %DIM%Downloading Android platform-tools from Google...%RST%
powershell.exe -NoProfile -Command ^
    "$ProgressPreference = 'SilentlyContinue'; $ErrorActionPreference = 'Stop';" ^
    "[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12;" ^
    "$archive = Join-Path $env:toolsDir ('platform-tools-' + [Guid]::NewGuid().ToString('N') + '.zip');" ^
    "Add-Type -AssemblyName System.IO.Compression.FileSystem;" ^
    "$staging = $archive + '.unpacked';" ^
    "try { Invoke-WebRequest -UseBasicParsing -TimeoutSec 90 -Uri 'https://dl.google.com/android/repository/platform-tools-latest-windows.zip' -OutFile $archive; [IO.Compression.ZipFile]::ExtractToDirectory($archive, $staging);" ^
    "$tools = Join-Path $staging 'platform-tools'; if (!(Test-Path -LiteralPath (Join-Path $tools 'adb.exe'))) { throw 'ADB is missing from the download' };" ^
    "Copy-Item -LiteralPath $tools -Destination $env:toolsDir -Recurse -Force }" ^
    "finally { foreach ($file in @($archive, $staging)) { if (Test-Path -LiteralPath $file) { Remove-Item -LiteralPath $file -Recurse -Force } } }"
if errorlevel 1 goto toolsFailed
if not exist "%adbPath%" goto toolsFailed

:checkTools
"%adbPath%" version >nul 2>&1 && goto checkReleases

:toolsFailed
echo   %RED%[FAIL]%RST% Could not prepare ADB. Check your internet connection and try again.
echo   %DIM%Manual download: https://developer.android.com/tools/releases/platform-tools%RST%
echo   %DIM%Extract the platform-tools folder beside setup-watch.bat, then press R.%RST%
choice /c RC /n /m "  [R]etry or [C]ancel: "
if errorlevel 2 goto cancelled
if errorlevel 1 goto setup
goto cancelled

:checkReleases
echo   %GREEN%[OK]%RST%   ADB ready
set "ghTag="
set "ghWearVer="
set "ghWearCode="
set "ipaStatus="
set "releaseMeta=%TEMP%\loxis-release-%runId%.tmp"
if defined checkOnly goto connectionSetup
if defined repairOnly goto connectionSetup
if defined skipUpdateCheck goto locateApk
powershell.exe -NoProfile -ExecutionPolicy Bypass -Command "$src = Get-Content -LiteralPath $env:selfBat -Raw -Encoding UTF8; $m = [regex]::Match($src, '(?s)###PS_RELEASE_BEGIN###\r?\n(.*?)\r?\n###PS_RELEASE_END###'); if (-not $m.Success) { throw 'Missing release block' }; & ([scriptblock]::Create($m.Groups[1].Value))"
if errorlevel 1 (
    echo   %AMBER%[WARN]%RST% GitHub release check unavailable; continuing with local files.
)

:locateApk
if exist "%releaseMeta%" (
    for /f "usebackq tokens=1* delims==" %%A in ("%releaseMeta%") do (
        if /i "%%A"=="ghTag" set "ghTag=%%B"
        if /i "%%A"=="ghWearVer" set "ghWearVer=%%B"
        if /i "%%A"=="ghWearCode" set "ghWearCode=%%B"
        if /i "%%A"=="ipaStatus" set "ipaStatus=%%B"
    )
)
if exist "%releaseMeta%" del /q "%releaseMeta%" >nul 2>&1
set "apkPath=%toolsDir%Loxis-WearOS.apk"
if not exist "%apkPath%" set "apkPath=%toolsDir%..\Loxis-WearOS.apk"
if not exist "%apkPath%" set "apkPath=%toolsDir%..\wear-app\app\build\outputs\apk\debug\app-debug.apk"
if not exist "%apkPath%" (
    echo   %RED%[FAIL]%RST% Loxis-WearOS.apk not found.
    echo   %DIM%Place Loxis-WearOS.apk beside setup-watch.bat or download a release when online.%RST%
    goto failed
)
echo   %GREEN%[OK]%RST%   Local APK ready

:connectionSetup
setlocal EnableDelayedExpansion
set "pairAddr="
set "setupMode="
set "installedVer="
set "installedCode="
set "fullAlready="

if defined checkOnly (
    call :step "2/2" "Verify Wear OS over Wireless debugging"
) else (
    if defined repairOnly (call :step "2/3" "Connect to Watch") else call :step "2/5" "Connect to Watch via Wireless Debugging"
)
echo   %DIM%Keep the watch awake and on the same Wi-Fi as this PC.%RST%
echo   %DIM%Watch: Settings ^> Developer options ^> Wireless debugging%RST%
if defined watchAddr goto checkConnection

:address
set "probeMode=discover"
goto askAddress

:pair
if defined checkOnly goto address
set "probeMode=pair"

:askAddress
set "discoverFile=!TEMP!\loxis-discover-!runId!.tmp"
if exist "!discoverFile!" del /q "!discoverFile!" >nul 2>&1
set "watchAddr="
set "requestedPair="
call :probeAdb
if errorlevel 1 goto failed
if not exist "!discoverFile!" goto cancelled
for /f "usebackq tokens=1* delims==" %%A in ("!discoverFile!") do (
    if /i "%%A"=="CONNECT" set "watchAddr=%%B"
    if /i "%%A"=="PAIR" set "requestedPair=%%B"
)
del /q "!discoverFile!" >nul 2>&1
if defined watchAddr goto checkConnection
if not defined requestedPair goto cancelled
set "pairAddr=!requestedPair!"
set "endpoint=!pairAddr!"
call :validateAddress
if errorlevel 1 goto pair

echo.
echo   %M2%Enter the 6-digit code at the ADB prompt below.%RST%
"!adbPath!" pair "!pairAddr!"
if errorlevel 1 goto pairFailed
echo.
echo   %DIM%If ADB says "Successfully paired", close "Pair new device".%RST%
echo   %DIM%The main Wireless debugging screen shows the connection port.%RST%
choice /c CPQ /n /m "  [C] Continue   [P] Pair again   [Q] Quit   > "
if errorlevel 3 goto cancelled
if errorlevel 2 goto pair
if not errorlevel 1 goto cancelled
goto address

:pairFailed
echo   %RED%[FAIL]%RST% Pairing failed. Use a fresh pairing address and code.
goto address

:checkConnection
set "endpoint=!watchAddr!"
call :validateAddress
if errorlevel 1 goto address
if "!watchAddr!"=="!pairAddr!" (
    echo   %AMBER%[WARN]%RST% That was the pairing address. Go back one screen on the watch.
    goto address
)
echo   %DIM%Verifying !watchAddr!... Keep the watch awake. Please wait.%RST%
set "watchSerial="
set "connectFile=!TEMP!\loxis-connect-!runId!.tmp"
set "probeMode=connect"
if exist "!connectFile!" del /q "!connectFile!" >nul 2>&1
call :probeAdb
if errorlevel 1 goto connectFailed
if exist "!connectFile!" (
    for /f "usebackq tokens=1* delims==" %%A in ("!connectFile!") do (
        if /i "%%A"=="TARGET" set "watchSerial=%%B"
    )
    del /q "!connectFile!" >nul 2>&1
)
if not defined watchSerial goto connectFailed
set "installedVer="
set "installedCode="
set "fullAlready="
echo   %GREEN%[OK]%RST%   Verified watch at !watchAddr!
if defined checkOnly (
    echo   %GREEN%Connection check passed.%RST% No APK installed or watch settings changed.
    echo   %DIM%Run setup-watch.bat to install or update Loxis.%RST%
    if not defined noPause pause
    exit /b 0
)

if defined repairOnly goto repairOnly
call :step "3/5" "Version Status and Setup Mode"
set "watchInfoFile=!TEMP!\loxis-watchinfo-!runId!.tmp"
if exist "!watchInfoFile!" del /q "!watchInfoFile!" >nul 2>&1
powershell.exe -NoProfile -ExecutionPolicy Bypass -Command "$src = Get-Content -LiteralPath $env:selfBat -Raw -Encoding UTF8; $m = [regex]::Match($src, '(?s)###PS_WATCHINFO_BEGIN###\r?\n(.*?)\r?\n###PS_WATCHINFO_END###'); if ($m.Success) { & ([scriptblock]::Create($m.Groups[1].Value)) }"
if exist "!watchInfoFile!" (
    for /f "usebackq tokens=1* delims==" %%A in ("!watchInfoFile!") do (
        if /i "%%A"=="INSTALLED_VER" set "installedVer=%%B"
        if /i "%%A"=="INSTALLED_CODE" set "installedCode=%%B"
        if /i "%%A"=="FULL_ALREADY" set "fullAlready=%%B"
    )
    del /q "!watchInfoFile!" >nul 2>&1
)

if defined installedVer (
    echo   %DIM%On watch     :%RST% %WHITE%Loxis !installedVer! ^(code !installedCode!^)%RST%
) else (
    echo   %DIM%On watch     :%RST% %DIM%Not installed yet%RST%
)
if defined ghTag (
    if defined ghWearCode (
        echo   %DIM%GitHub latest:%RST% %M2%!ghTag! ^(Wear OS !ghWearVer! / code !ghWearCode!^)%RST%
    ) else (
        echo   %DIM%GitHub latest:%RST% %M2%!ghTag!%RST%
    )
)
echo.

echo   %DIM%Install, Update and Repair verify Runtime = 3 and Force BLE = 1.%RST%
echo   %DIM%Removing an old Android bond or restarting requires confirmation.%RST%
echo.
if defined installedVer (
    echo   %M2%%BOLD%[U] Update%RST% %DIM%Replace APK and verify SysProxy and companion%RST%
    echo   %M2%%BOLD%[B] Basic%RST%  %DIM%Install + SysProxy settings, Bluetooth, notifications, background%RST%
    echo   %M2%%BOLD%[F] Full%RST%   %DIM%Also enables files/media, contacts/calls, listener, DND, bezel%RST%
    echo   %M2%%BOLD%[R] Repair%RST% %DIM%SysProxy and companion check without reinstalling%RST%
    echo   %DIM%[C] Cancel%RST%
    echo.
    choice /c UBFRC /n /m "  Choose [U]pdate, [B]asic, [F]ull, [R]epair or [C]ancel: "
    if errorlevel 5 goto cancelled
    if errorlevel 4 goto repairOnly
    if not errorlevel 1 goto cancelled
    if errorlevel 3 (set "setupMode=full") else if errorlevel 2 (set "setupMode=basic") else set "setupMode=update"
) else (
    echo   %M2%%BOLD%[B] Basic%RST%  %DIM%Checks the companion and SysProxy first, then installs Loxis%RST%
    echo   %M2%%BOLD%[F] Full%RST%   %DIM%Also enables files/media, contacts/calls, listener, DND, bezel%RST%
    echo   %M2%%BOLD%[R] Repair%RST% %DIM%SysProxy and companion check without reinstalling%RST%
    echo   %DIM%[C] Cancel%RST%
    echo.
    choice /c BFRC /n /m "  Choose [B]asic, [F]ull, [R]epair or [C]ancel: "
    if errorlevel 4 goto cancelled
    if errorlevel 3 goto repairOnly
    if not errorlevel 1 goto cancelled
    if errorlevel 2 (set "setupMode=full") else set "setupMode=basic"
)

:installOnWatch
if not defined installedVer (
    call :prepareFirstInstall
    if errorlevel 1 goto failed
)
call :step "4/5" "Installing / Updating Loxis on Watch"
echo   %DIM%Keep the watch awake until installation finishes...%RST%
"!adbPath!" -s "!watchSerial!" install -r -t "!apkPath!" || goto installFailed
echo   %GREEN%[OK]%RST%   Loxis-WearOS.apk installed

if /i "!setupMode!"=="update" goto updateOnly

"!adbPath!" -s "!watchSerial!" shell pm grant com.loxis.wear android.permission.WRITE_SECURE_SETTINGS || goto grantFailed
echo   %GREEN%[OK]%RST%   Granted WRITE_SECURE_SETTINGS

if /i "!setupMode!"=="full" (
    "!adbPath!" -s "!watchSerial!" shell appops set com.loxis.wear MANAGE_EXTERNAL_STORAGE allow >nul 2>&1 && (
        echo   %GREEN%[OK]%RST%   Granted external storage access
    ) || (
        echo   %AMBER%[WARN]%RST% Could not grant MANAGE_EXTERNAL_STORAGE via appops
    )
)

"!adbPath!" -s "!watchSerial!" shell dumpsys deviceidle whitelist +com.loxis.wear >nul 2>&1 && (
    echo   %GREEN%[OK]%RST%   Added Loxis to battery optimization whitelist
) || (
    echo   %AMBER%[WARN]%RST% Could not add com.loxis.wear to deviceidle whitelist
)

if /i not "!setupMode!"=="full" goto permissions

"!adbPath!" -s "!watchSerial!" shell cmd notification allow_listener com.loxis.wear/com.gw7.netbridge.ancs.TelegramNotificationListenerService >nul 2>&1 && (
    echo   %GREEN%[OK]%RST%   Enabled notification listener
) || (
    echo   %AMBER%[WARN]%RST% Could not enable NotificationListenerService
)

"!adbPath!" -s "!watchSerial!" shell cmd notification allow_dnd com.loxis.wear >nul 2>&1 && (
    echo   %GREEN%[OK]%RST%   Granted Do Not Disturb access
) || (
    echo   %AMBER%[WARN]%RST% Could not grant Do Not Disturb access
)

set "a11yService=com.loxis.wear/com.gw7.netbridge.media.BezelAndOutputBridgeService"
set "curA11y="
set "newA11y="
set "a11yRead="
for /f "usebackq delims=" %%S in (`""!adbPath!" -s "!watchSerial!" shell settings get secure enabled_accessibility_services ^&^& echo A11Y_READ_OK"`) do (
    if "%%S"=="A11Y_READ_OK" (set "a11yRead=1") else set "curA11y=%%S"
)
if defined a11yRead (
    if not defined curA11y (
        set "newA11y=!a11yService!"
    ) else if /i "!curA11y!"=="null" (
        set "newA11y=!a11yService!"
    ) else (
        set "checkA11y=:!curA11y!:"
        if "!checkA11y::com.loxis.wear/com.gw7.netbridge.media.BezelAndOutputBridgeService:=:!"=="!checkA11y!" set "newA11y=!curA11y!:!a11yService!"
    )
    if defined newA11y (
        "!adbPath!" -s "!watchSerial!" shell settings put secure enabled_accessibility_services "!newA11y!" >nul 2>&1 || echo   %AMBER%[WARN]%RST% Could not register accessibility service
    )
    "!adbPath!" -s "!watchSerial!" shell settings put secure accessibility_enabled 1 >nul 2>&1 && (
        echo   %GREEN%[OK]%RST%   Enabled bezel/media accessibility service
    ) || (
        echo   %AMBER%[WARN]%RST% Could not enable accessibility
    )
) else (
    echo   %AMBER%[WARN]%RST% Could not read enabled accessibility services
)

:permissions
set "extraPermissions="
if /i "!setupMode!"=="full" set "extraPermissions=android.permission.READ_CONTACTS android.permission.WRITE_CONTACTS android.permission.READ_CALL_LOG android.permission.WRITE_CALL_LOG android.permission.READ_MEDIA_IMAGES android.permission.READ_MEDIA_VIDEO android.permission.READ_MEDIA_AUDIO"
for %%P in (
    android.permission.BLUETOOTH_CONNECT
    android.permission.BLUETOOTH_SCAN
    android.permission.POST_NOTIFICATIONS
    %extraPermissions%
) do (
    "!adbPath!" -s "!watchSerial!" shell pm grant com.loxis.wear %%P 2>nul || echo   %AMBER%[WARN]%RST% Could not grant %%P
    if "%%P"=="android.permission.POST_NOTIFICATIONS" (
        "!adbPath!" -s "!watchSerial!" shell appops set com.loxis.wear POST_NOTIFICATION allow 2>nul || echo   %AMBER%[WARN]%RST% Could not set POST_NOTIFICATION appop
    )
)
echo   %GREEN%[OK]%RST%   Runtime permissions applied

if /i not "!setupMode!"=="full" goto companionCheck
call :runShellDelegate
goto companionCheck

:updateOnly
echo   %GREEN%[OK]%RST%   Existing app data and granted permissions preserved
if /i "!fullAlready!"=="1" (
    call :runShellDelegate
)
if /i "!ipaStatus!"=="unchanged" (
    echo   %M2%[INFO]%RST% iPhone package is unchanged from the previous published watch release.
) else if /i "!ipaStatus!"=="changed" (
    echo   %AMBER%[INFO]%RST% New Loxis.ipa is included in this release — refresh/update Loxis on iPhone via SideStore too.
)

goto companionCheck

:repairOnly
set "setupMode=repair"
if defined repairOnly (
    call :step "3/3" "Repair SysProxy"
) else (
    call :step "4/5" "Repair only - no installation"
)
echo   %DIM%Set Runtime to 3 and Force BLE to 1 if needed.%RST%
echo   %DIM%Forgetting a phone or restarting needs separate confirmation.%RST%
choice /c YC /n /m "  [Y] Continue   [C] Cancel   > "
if errorlevel 2 goto cancelled
if not errorlevel 1 goto cancelled

:companionCheck
if not defined repairOnly call :step "5/5" "SysProxy and Android companion"
set "probeMode=repair"
call :probeAdb
if errorlevel 1 goto failed
if /i not "!setupMode!"=="repair" goto finished
if not defined noPause pause
exit /b 0

:finished
echo.
echo   %M1%────────────────────────────────────────────────────────────%RST%
echo   %GREEN%%BOLD%Loxis installation and watch setup finished.%RST%
echo   %DIM%Open Loxis on the watch and allow any permissions it requests,%RST%
echo   %DIM%then open Loxis on your iPhone and tap Start bridge.%RST%
echo   %M1%────────────────────────────────────────────────────────────%RST%
if not defined noPause (
    echo.
    pause
)
exit /b 0

:runShellDelegate
set "remoteApk="
for /f "usebackq tokens=1* delims=:" %%A in (`""!adbPath!" -s "!watchSerial!" shell pm path com.loxis.wear"`) do (
    if /i "%%A"=="package" if not defined remoteApk set "remoteApk=%%B"
)
if defined remoteApk (
    "!adbPath!" -s "!watchSerial!" shell "CLASSPATH=!remoteApk! app_process /system/bin com.gw7.netbridge.ShellDelegateInit" >nul 2>&1 && (
        echo   %GREEN%[OK]%RST%   Shell notification delegation initialized
    ) || (
        echo   %AMBER%[WARN]%RST% ShellDelegateInit skipped ^(local ANCS fallback stays active^)
    )
) else (
    echo   %AMBER%[WARN]%RST% Could not locate installed APK for ShellDelegateInit
)
exit /b 0


:prepareFirstInstall
echo.
echo   Checking the Android companion and SysProxy before the first installation.
set "probeMode=prepare"
call :probeAdb
if errorlevel 1 (
    echo   The APK has not been installed. Resolve the message above, then run setup-watch.bat again.
    exit /b 1
)
exit /b 0

:probeAdb
powershell.exe -NoProfile -Command "$src = Get-Content -LiteralPath $env:selfBat -Raw -Encoding UTF8; $m = [regex]::Match($src, '(?s)###PS_CONNECT_BEGIN###\r?\n(.*?)\r?\n###PS_CONNECT_END###'); if (-not $m.Success) { throw 'Missing ADB connection block' }; & ([scriptblock]::Create($m.Groups[1].Value))"
exit /b %errorlevel%

:validateAddress
setlocal DisableDelayedExpansion
powershell.exe -NoProfile -Command ^
    "$a = $env:endpoint;" ^
    "if ($a -match '^[0-9]+$') { Write-Host '  [WARN] Enter the full IP address AND port, including the colon.' -ForegroundColor Yellow; exit 1 };" ^
    "if ($a -notmatch '^((?:[0-9]{1,3}\.){3}[0-9]{1,3}):([0-9]{1,5})$') { Write-Host '  [WARN] Format must be IPv4:port, e.g. 192.168.1.50:40891.' -ForegroundColor Yellow; exit 1 };" ^
    "$ip = $Matches[1]; $port = [int]$Matches[2];" ^
    "foreach ($part in $ip.Split('.')) { if ([int]$part -gt 255 -or $part -match '^0[0-9]') { Write-Host '  [WARN] Check the IP address on your watch.' -ForegroundColor Yellow; exit 1 } };" ^
    "if ($ip -match '^(0|127)\.' -or [int]$ip.Split('.')[0] -ge 224) { Write-Host '  [WARN] Use the Wi-Fi IP address of your watch.' -ForegroundColor Yellow; exit 1 };" ^
    "if ($port -lt 1 -or $port -gt 65535) { Write-Host '  [WARN] Check the port number after the colon.' -ForegroundColor Yellow; exit 1 }; exit 0"
if errorlevel 1 (
    endlocal
    exit /b 1
)
endlocal
exit /b 0

:connectFailed
echo.
echo   %RED%[FAIL]%RST% Could not connect to !watchAddr!.
echo   %DIM%Wake the watch, verify Wi-Fi on both devices, and re-read IP:port.%RST%
if defined checkOnly if defined noPause exit /b 1
goto address

:installFailed
echo.
echo   %RED%[FAIL]%RST% Android could not install Loxis ^(see error above^).
echo   %DIM%For INSTALL_FAILED_UPDATE_INCOMPATIBLE, uninstall the old beta first.%RST%
goto retryInstall

:grantFailed
echo.
echo   %RED%[FAIL]%RST% Loxis was installed, but WRITE_SECURE_SETTINGS could not be granted.
echo   %DIM%Check the watch screen for any permission prompt and keep ADB debugging on.%RST%

:retryInstall
choice /c RAC /n /m "  [R]etry on this address, [A]nother address or [C]ancel: "
if errorlevel 3 goto cancelled
if errorlevel 2 goto address
if errorlevel 1 goto checkConnection

:cancelled
echo.
echo   %AMBER%Setup cancelled.%RST%
exit /b 1

:invalidArgs
echo   %RED%[FAIL]%RST% Expected at most one watch IP:port. See --help.
:failed
echo.
echo   %RED%Loxis setup did not complete.%RST%
if not defined noPause (
    echo.
    pause
)
exit /b 1

:help
call :banner
echo   %BOLD%Usage:%RST% %~nx0 [IP:port] [--check or --repair] [--nopause] [--skip-update-check]
echo   %DIM%- --repair restores SysProxy settings without APK installation.%RST%
echo   %DIM%- --check verifies the watch connection without pairing or installing Loxis.%RST%
echo.
echo   %DIM%- Checks GitHub Releases (geclon/Loxis, including betas) with SHA-256 verification.%RST%
echo   %DIM%- Works offline too: place Loxis-WearOS.apk beside this script.%RST%
echo   %DIM%- Looks for a Wireless debugging endpoint via adb mdns when available.%RST%
echo   %DIM%- Modes: [U]pdate (when already installed), [B]asic, [F]ull, [R]epair, [C]ancel.%RST%
echo   %DIM%- --nopause skips the final pause; --skip-update-check skips GitHub check.%RST%
exit /b 0


:initUi
set "ESC="
for /f "delims=" %%E in ('powershell.exe -NoProfile -Command "try { $t='using System;using System.Runtime.InteropServices;public class Vt{[DllImport(\"kernel32.dll\",CharSet=CharSet.Unicode)]public static extern IntPtr CreateFileW(string n,uint a,uint s,IntPtr sec,uint d,uint f,IntPtr t);[DllImport(\"kernel32.dll\")]public static extern bool GetConsoleMode(IntPtr h,out int m);[DllImport(\"kernel32.dll\")]public static extern bool SetConsoleMode(IntPtr h,int m);[DllImport(\"kernel32.dll\")]public static extern bool CloseHandle(IntPtr h);}'; Add-Type $t; $h=[Vt]::CreateFileW('CONOUT$',[uint32]0xC0000000L,3,[IntPtr]::Zero,3,0,[IntPtr]::Zero); if($h -ne [IntPtr](-1)){ $m=0; if([Vt]::GetConsoleMode($h,[ref]$m)){ [void][Vt]::SetConsoleMode($h,$m -bor 4) }; [void][Vt]::CloseHandle($h) } } catch {}; [Console]::Write([char]27)"') do set "ESC=%%E"
if defined ESC (
    set "M1=%ESC%[38;2;167;243;208m"
    set "M2=%ESC%[38;2;94;234;212m"
    set "M3=%ESC%[38;2;45;212;191m"
    set "M4=%ESC%[38;2;20;184;166m"
    set "WHITE=%ESC%[97m"
    set "DIM=%ESC%[38;2;148;163;184m"
    set "GREEN=%ESC%[38;2;74;222;128m"
    set "AMBER=%ESC%[38;2;251;191;36m"
    set "RED=%ESC%[38;2;248;113;113m"
    set "BOLD=%ESC%[1m"
    set "RST=%ESC%[0m"
) else (
    set "M1=" & set "M2=" & set "M3=" & set "M4=" & set "WHITE=" & set "DIM=" & set "GREEN=" & set "AMBER=" & set "RED=" & set "BOLD=" & set "RST="
)
exit /b 0

:banner
echo.
echo   %M1%██╗      ██████╗ ██╗  ██╗██╗███████╗%RST%
echo   %M2%██║     ██╔═══██╗╚██╗██╔╝██║██╔════╝%RST%
echo   %M2%██║     ██║   ██║ ╚███╔╝ ██║███████╗%RST%
echo   %M3%██║     ██║   ██║ ██╔██╗ ██║╚════██║%RST%
echo   %M4%███████╗╚██████╔╝██╔╝ ██╗██║███████║%RST%
echo   %M4%╚══════╝ ╚═════╝ ╚═╝  ╚═╝╚═╝╚══════╝%RST%
echo.
echo   %WHITE%%BOLD%Loxis%RST%  %DIM%Wear OS Watch Setup  v1.0.0-beta.3  ·  iPhone Companion Bridge%RST%
echo   %M1%────────────────────────────────────────────────────────────%RST%
echo.
exit /b 0

:step
echo.
echo   %M2%%BOLD%[%~1]%RST% %WHITE%%BOLD%%~2%RST%
echo   %DIM%────────────────────────────────────────────────────────────%RST%
exit /b 0

###PS_RELEASE_BEGIN###
$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
Add-Type -AssemblyName System.IO.Compression.FileSystem

$e = [char]27
$mint  = "$e[38;2;94;234;212m"
$green = "$e[38;2;74;222;128m"
$amber = "$e[38;2;251;191;36m"
$red   = "$e[38;2;248;113;113m"
$dim   = "$e[38;2;148;163;184m"
$white = "$e[97m"
$bold  = "$e[1m"
$rst   = "$e[0m"

function Parse-ReleaseMetadata {
    param(
        [object[]]$Releases
    )
    if (-not $Releases -or $Releases.Count -eq 0) { return $null }
    $latest = $Releases | Where-Object { $_.assets.name -contains "Loxis-Watch.zip" } | Select-Object -First 1
    if (-not $latest) { return $null }
    $tag = "$($latest.tag_name)".Trim()
    $body = "$($latest.body)"

    $wearVer = ""
    $wearCode = ""
    if ($body -match 'Wear OS\s+([^\s\(]+)\s*\((\d+)\)') {
        $wearVer = $Matches[1]
        $wearCode = $Matches[2]
    }

    $watchZipAsset = $latest.assets | Where-Object { $_.name -eq "Loxis-Watch.zip" } | Select-Object -First 1
    $sumsAsset = $latest.assets | Where-Object { $_.name -eq "SHA256SUMS.txt" } | Select-Object -First 1
    $previous = $Releases | Where-Object { $_.tag_name -ne $tag -and $_.assets.name -contains "Loxis-Watch.zip" } | Select-Object -First 1
    $prevSumsAsset = $previous.assets | Where-Object { $_.name -eq "SHA256SUMS.txt" } | Select-Object -First 1

    return [PSCustomObject]@{
        Tag              = $tag
        Name             = "$($latest.name)".Trim()
        Prerelease       = [bool]$latest.prerelease
        WearVer          = $wearVer
        WearCode         = $wearCode
        WatchZipUrl      = if ($watchZipAsset) { "$($watchZipAsset.browser_download_url)" } else { "" }
        SumsUrl          = if ($sumsAsset) { "$($sumsAsset.browser_download_url)" } else { "" }
        PrevSumsUrl      = if ($prevSumsAsset) { "$($prevSumsAsset.browser_download_url)" } else { "" }
        WatchOnlyHint    = ($body -match '(?i)watch-only|no iPhone update')
    }
}

function Get-HttpText {
    param([string]$Url)
    $resp = Invoke-WebRequest -UseBasicParsing -Uri $Url -TimeoutSec 8
    if ($resp.Content -is [byte[]]) {
        return [Text.Encoding]::UTF8.GetString($resp.Content)
    }
    return "$($resp.Content)"
}

function Parse-Sha256Sums {
    param([string]$Text)
    $map = @{}
    foreach ($ln in ($Text -split "\r?\n")) {
        if ($ln -match '^\s*([0-9A-Fa-f]{64})\s+\*?(.+?)\s*$') {
            $map[$Matches[2]] = $Matches[1].ToLowerInvariant()
        }
    }
    return $map
}

$toolsDir = $env:toolsDir
$selfBat = $env:selfBat
$metaPath = $env:releaseMeta
$localTagPath = Join-Path $toolsDir ".loxis-release-tag"
$localApk = Join-Path $toolsDir "Loxis-WearOS.apk"

$localTag = ""
if (Test-Path -LiteralPath $localTagPath) {
    $localTag = (Get-Content -LiteralPath $localTagPath -Raw -Encoding UTF8).Trim()
}

$headers = @{ "User-Agent" = "Loxis-Watch-Setup/1.0"; "Accept" = "application/vnd.github+json" }
try {
    $releasesRaw = Invoke-RestMethod -Uri "https://api.github.com/repos/geclon/Loxis/releases?per_page=10" -Headers $headers -TimeoutSec 6
    $releases = @($releasesRaw)
}
catch {
    Write-Host "  ${dim}[INFO] Could not reach GitHub Releases (using local files).${rst}"
    exit 0
}

$info = Parse-ReleaseMetadata -Releases $releases
if ($null -eq $info -or [string]::IsNullOrEmpty($info.WatchZipUrl)) {
    exit 0
}

$ipaStatus = "unknown"
$sumsMap = @{}
if (-not [string]::IsNullOrEmpty($info.SumsUrl)) {
    try {
        $sumsText = Get-HttpText -Url $info.SumsUrl
        $sumsMap = Parse-Sha256Sums -Text $sumsText
        if ($info.WatchOnlyHint) {
            $ipaStatus = "unchanged"
        } elseif (-not [string]::IsNullOrEmpty($info.PrevSumsUrl)) {
            $prevSumsText = Get-HttpText -Url $info.PrevSumsUrl
            $prevMap = Parse-Sha256Sums -Text $prevSumsText
            if ($sumsMap.ContainsKey("Loxis.ipa") -and $prevMap.ContainsKey("Loxis.ipa")) {
                if ($sumsMap["Loxis.ipa"] -eq $prevMap["Loxis.ipa"]) {
                    $ipaStatus = "unchanged"
                } else {
                    $ipaStatus = "changed"
                }
            }
        }
    } catch { }
}

$metaLines = @(
    "ghTag=$($info.Tag)",
    "ghWearVer=$($info.WearVer)",
    "ghWearCode=$($info.WearCode)",
    "ipaStatus=$ipaStatus"
)
[IO.File]::WriteAllLines($metaPath, $metaLines, (New-Object System.Text.UTF8Encoding($false)))

$preBadge = if ($info.Prerelease) { " [pre-release]" } else { "" }
$verDesc = if ($info.WearCode) { " (Wear OS $($info.WearVer) / code $($info.WearCode))" } else { "" }
Write-Host "  ${mint}[REL]${rst}  Latest watch package on GitHub: ${white}${bold}$($info.Tag)${rst}${dim}$verDesc$preBadge${rst}"

$hasLocalApk = Test-Path -LiteralPath $localApk
if ($hasLocalApk -and $localTag -eq $info.Tag) {
    Write-Host "  ${green}[OK]${rst}   Local APK is marked as $($info.Tag)."
    exit 0
}

if (-not $sumsMap.ContainsKey("Loxis-Watch.zip")) {
    Write-Host "  [WARN] No ZIP checksum published. Keeping local files."
    exit 0
}
$promptMsg = if (-not $hasLocalApk) {
    "  Local Loxis-WearOS.apk is missing. Download $($info.Tag) from GitHub? [Y/N]"
} elseif (-not [string]::IsNullOrEmpty($localTag)) {
    "  Newer release available ($localTag -> $($info.Tag)). Download & verify SHA-256? [Y/N]"
} else {
    "  Download $($info.Tag) from GitHub and verify SHA-256 (or N to use local APK)? [Y/N]"
}

$ans = Read-Host $promptMsg
if ($ans -notmatch '^(y|yes)$') {
    Write-Host "  ${dim}[SKIP] Using local APK files.${rst}"
    exit 0
}

$staging = Join-Path ([IO.Path]::GetTempPath()) ("loxis-rel-" + [Guid]::NewGuid().ToString("N"))
$zipFile = Join-Path $staging "Loxis-Watch.zip"
$unpackDir = Join-Path $staging "unpacked"
New-Item -ItemType Directory -Force -Path $staging | Out-Null

try {
    Write-Host "  ${dim}Downloading Loxis-Watch.zip ($($info.Tag))...${rst}"
    $ProgressPreference = "SilentlyContinue"
    Invoke-WebRequest -UseBasicParsing -TimeoutSec 60 -Uri $info.WatchZipUrl -OutFile $zipFile

    if ($sumsMap.ContainsKey("Loxis-Watch.zip")) {
        $expectedHash = $sumsMap["Loxis-Watch.zip"]
        $actualHash = (Get-FileHash -LiteralPath $zipFile -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($actualHash -ne $expectedHash) {
            Write-Host "  ${red}[FAIL]${rst} SHA-256 verification failed for Loxis-Watch.zip!"
            Write-Host "         Expected: $expectedHash"
            Write-Host "         Actual  : $actualHash"
            exit 1
        }
        Write-Host "  ${green}[OK]${rst}   SHA-256 verified ($($actualHash.Substring(0, 12))...)"
    }

    [IO.Compression.ZipFile]::ExtractToDirectory($zipFile, $unpackDir)
    $newApk = Join-Path $unpackDir "Loxis-WearOS.apk"
    if (-not (Test-Path -LiteralPath $newApk)) {
        Write-Host "  ${red}[FAIL]${rst} Downloaded archive does not contain Loxis-WearOS.apk."
        exit 1
    }

    foreach ($fname in @("Loxis-WearOS.apk", "LICENSE", "NOTICE.md", "THIRD_PARTY_NOTICES.md")) {
        $srcItem = Join-Path $unpackDir $fname
        if (Test-Path -LiteralPath $srcItem) {
            Copy-Item -LiteralPath $srcItem -Destination (Join-Path $toolsDir $fname) -Force
        }
    }
    $licDir = Join-Path $unpackDir "LICENSES"
    if (Test-Path -LiteralPath $licDir) {
        Copy-Item -LiteralPath $licDir -Destination $toolsDir -Recurse -Force
    }

    [IO.File]::WriteAllText($localTagPath, $info.Tag, (New-Object System.Text.UTF8Encoding($false)))
    Write-Host "  ${green}[OK]${rst}   Extracted $($info.Tag) into setup folder."

}
finally {
    if (Test-Path -LiteralPath $staging) {
        Remove-Item -LiteralPath $staging -Recurse -Force -ErrorAction SilentlyContinue
    }
}

exit 0
###PS_RELEASE_END###

###PS_CONNECT_BEGIN###
$ErrorActionPreference = 'Stop'

function Invoke-LoxisAdb {
    param([string[]]$AdbArgs, [int]$TimeoutMs = 2500)
    # Discovery, connecting and listing transports are host operations. Device
    # operations pass the selected transport explicitly, including during probes.
    $p = New-Object System.Diagnostics.Process
    $p.StartInfo.FileName = $env:adbPath
    if ($IsLinux -or $IsMacOS) {
        foreach ($arg in $AdbArgs) { $p.StartInfo.ArgumentList.Add($arg) }
    } else {
        $p.StartInfo.Arguments = ($AdbArgs | ForEach-Object { '"' + $_ + '"' }) -join ' '
    }
    $p.StartInfo.UseShellExecute = $false
    $p.StartInfo.CreateNoWindow = $true
    $p.StartInfo.RedirectStandardOutput = $true
    $p.StartInfo.RedirectStandardError = $true
    try {
        [void]$p.Start()
        $out = $p.StandardOutput.ReadToEndAsync()
        $err = $p.StandardError.ReadToEndAsync()
        if (-not $p.WaitForExit($TimeoutMs)) {
            try { $p.Kill() } catch {}
            return [pscustomobject]@{ Code = -1; Text = 'ADB client timed out.' }
        }
        if (-not [System.Threading.Tasks.Task]::WaitAll([System.Threading.Tasks.Task[]]@($out, $err), 500)) {
            return [pscustomobject]@{ Code = -1; Text = 'ADB output timed out.' }
        }
        return [pscustomobject]@{
            Code = $p.ExitCode
            Stdout = $out.Result.Trim()
            Stderr = $err.Result.Trim()
            Text = (($out.Result + [Environment]::NewLine + $err.Result).Trim())
        }
    } catch {
        return [pscustomobject]@{ Code = -1; Text = $_.Exception.Message }
    } finally {
        $p.Dispose()
    }
}

function Get-LoxisServices {
    param([string]$Text)
    foreach ($line in ($Text -split '\r?\n')) {
        # Windows may append " (2)" to an mDNS name after a conflict.
        if ($line -match '^\s*(.+?)\s+_adb-tls-connect\._tcp\.?\s+((?:[0-9]{1,3}\.){3}[0-9]{1,3}:[0-9]{1,5})\s*$') {
            [pscustomobject]@{ Name = $Matches[1].TrimEnd('.'); Address = $Matches[2] }
        }
    }
}

function Read-LoxisLine {
    param([string]$Label)
    # Keep the prompt and all editing on a fresh, short line. No cursor-up sequences.
    $prefix = '  ' + $Label + ' > '
    [Console]::WriteLine()
    [Console]::Write($prefix)
    if ([Console]::IsInputRedirected) {
        $line = [Console]::ReadLine()
        [Console]::WriteLine()
        if ($null -eq $line) { return 'Q' }
        return $line.Trim()
    }
    $line = ''
    while ($true) {
        $key = [Console]::ReadKey($true)
        if ($key.Key -eq 'Enter') {
            [Console]::WriteLine()
            return $line.Trim()
        }
        if ($key.Key -eq 'Escape') {
            [Console]::WriteLine()
            return 'Q'
        }
        if ($key.Key -eq 'Backspace') {
            if ($line.Length) {
                $line = $line.Substring(0, $line.Length - 1)
                [Console]::Write([string][char]8 + ' ' + [char]8)
            }
        } elseif ($line.Length -lt 24 -and -not [char]::IsControl($key.KeyChar)) {
            $line += $key.KeyChar
            [Console]::Write($key.KeyChar)
        }
    }
}

function Test-LoxisAddress {
    param([string]$Value)
    if ($Value -notmatch '^((?:[0-9]{1,3}\.){3}[0-9]{1,3}):([1-9][0-9]{0,4})$') { return $false }
    $ip = $Matches[1]
    $port = [int]$Matches[2]
    foreach ($part in $ip.Split('.')) {
        if ([int]$part -gt 255 -or $part -match '^0[0-9]') { return $false }
    }
    return ($port -le 65535 -and $ip -notmatch '^(0|127)\.' -and [int]$ip.Split('.')[0] -lt 224)
}

function Invoke-WatchCmd {
    param([string[]]$Tokens, [int]$WaitMs = 8000)
    if ([string]::IsNullOrWhiteSpace($env:watchSerial)) { throw 'No verified watch selected.' }
    $reply = Invoke-LoxisAdb (@('-s',$env:watchSerial) + $Tokens) $WaitMs
    # The ADB process exit code includes the remote shell exit status. Keep stdout
    # separate so diagnostic history in dumpsys cannot be mistaken for stderr.
    $adbError = '(?:adb(?:\.exe)?:|error: (?:device|no devices|more than one device|closed\b|protocol fault\b))'
    $isDump = $Tokens[0] -eq 'shell' -and $Tokens[1] -eq 'dumpsys'
    $failed = $reply.Code -ne 0 -or $reply.Stderr -match "(?m)^\s*$adbError" -or $reply.Stdout -match "\A\s*$adbError"
    if ($isDump) {
        # Some dumpsys failures return a successful process exit with one diagnostic line.
        $failed = $failed -or $reply.Stdout -match '\A(?:Can''t find service:|Permission Denial:)[^\r\n]*\z'
    } else {
        $failed = $failed -or $reply.Text -match '(?m)^\s*(?:Error:|Exception occurred|Permission denial|java\.lang\.\w+Exception)'
    }
    if ($failed) {
        throw ('ADB failed during ' + (($Tokens | Select-Object -First 2) -join ' ') + '. Check the watch connection and permissions.')
    }
    return $reply.Stdout
}

function Assert-Watch {
    $features = Invoke-WatchCmd @('shell','pm','list','features')
    if ($features -notmatch '(?m)^\s*feature:android\.hardware\.type\.watch\s*$') { throw 'Target is not a verified watch.' }
    $boot = ''
    try { $boot = Invoke-WatchCmd @('shell','cat','/proc/sys/kernel/random/boot_id') } catch {}
    if ($boot -notmatch '^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$') {
        # Some builds restrict /proc. Compare the same ADB transport instead.
        $list = Invoke-LoxisAdb @('devices','-l') 3000
        $matchLine = '(?m)^' + [regex]::Escape($env:watchSerial) + '[ \t]+device[ \t]+[^\r\n]*\btransport_id:(\d+)\b'
        if ($list.Code -ne 0 -or $list.Text -notmatch $matchLine) { throw 'Unable to confirm the watch session.' }
        $boot = 'transport-' + $Matches[1]
    }
    if ($script:watchBoot -and $script:watchBoot -ne $boot) { throw 'Watch changed or restarted. Connect again.' }
    $script:watchBoot = $boot
}

function Get-GlobalValue([string]$Key) {
    $v = Invoke-WatchCmd @('shell','settings','get','global',$Key)
    if ($v -notmatch '^(?:null|\d+)$') { throw ("Cannot read " + $Key + '.') }
    return $v
}

function Get-WearConnectivityDump {
    return (Invoke-WatchCmd @('shell','dumpsys','WearConnectivityService') 12000)
}

function Get-Companion([string]$Dump = '') {
    if (-not $Dump) { $Dump = Get-WearConnectivityDump }
    $rows = [regex]::Matches($Dump,'(?im)^\s*Companion address\s*[:=]\s*((?:[0-9a-f]{2}:){5}[0-9a-f]{2})\b[^\r\n]*?\bCompanion OS type\s*[:=]\s*(\w+)\b')
    if ($rows.Count -ne 1 -or [regex]::Matches($Dump,'(?im)^\s*Companion address\s*[:=]').Count -ne 1) { return $null }
    $addr = $rows[0].Groups[1].Value.ToUpperInvariant()
    $os = $rows[0].Groups[2].Value
    if ([regex]::Matches($Dump,'(?im)^[ \t]*Companion proxy[ \t]*\[').Count -gt 1) { return $null }
    $friendly = ''
    if ($Dump -match '(?im)^\s*Companion proxy\s*\[\s*((?:(?:XX|[0-9a-f]{2}):){5}[0-9a-f]{2})\s*\][ \t]*([^\r\n]+)') {
        $proxyMac = $Matches[1]
        $friendly = $Matches[2].Trim() -replace '[\p{C}]',''
        if (!(Test-BondAddressMatch $proxyMac $addr)) { return $null }
    }
    if ($addr -in @('00:00:00:00:00:00','FF:FF:FF:FF:FF:FF','02:00:00:00:00:00')) { return $null }
    $links = [regex]::Matches($Dump,'(?im)^[ \t]*Companion (?:connection state|connected)[ \t]*[:=][ \t]*([^\r\n]*)')
    $connection = if ($links.Count -gt 1) { 'unknown' } elseif ($links.Count -eq 1) {
        switch -Regex ($links[0].Groups[1].Value.Trim()) {
            '^(?:false|disconnected)$' { 'disconnected' }
            '^(?:true|connected)$' { 'connected' }
            default { 'unknown' }
        }
    }
    return [pscustomobject]@{Mac=$addr; OS=$os; Name=$friendly; Connection=$connection}
}

function Test-BondAddressMatch([string]$Left, [string]$Right) {
    $a = $Left.Split(':')
    $b = $Right.Split(':')
    if ($a.Count -ne 6 -or $b.Count -ne 6) { return $false }
    for ($i = 0; $i -lt 6; $i++) {
        if ($a[$i] -ne $b[$i] -and $a[$i] -ne 'XX' -and $b[$i] -ne 'XX') { return $false }
    }
    return $true
}

function Test-BondEntryMatch($Bond, [string]$Address) {
    return (($Bond.Address -and (Test-BondAddressMatch $Bond.Address $Address)) -or
        ($Bond.Alias -and (Test-BondAddressMatch $Bond.Alias $Address)))
}

function Parse-WatchCompanionState {
    param([string]$WearConnectivityText, [string]$BluetoothManagerText)

    # Some builds mask all but the final octet. The BR/EDR alias is not a separate bond.
    $mac = '(?:(?:[0-9a-f]{2}|XX):){5}[0-9a-f]{2}'
    $address = ''
    $companionName = ''
    if ($WearConnectivityText -match "(?m)^[ \t]*Companion address\s*[:=]\s*($mac)\b") {
        $address = $Matches[1]
    }
    if ($WearConnectivityText -match "(?m)^[ \t]*Companion proxy\s*\[\s*($mac)\s*\][ \t]*([^\r\n]*)") {
        if (!$address) { $address = $Matches[1] }
        $companionName = $Matches[2].Trim()
        if ($companionName -eq 'null') { $companionName = '' }
    }
    if (!$address -and $BluetoothManagerText -match "Tracked Companion Device:\s*($mac)\b") {
        $address = $Matches[1]
    }

    $appleUuid = '\b(?:00000000-deca-fade-deca-deafdecacafe|7905f431-b5ce-4e99-a40f-4b1e122d00d0|89d3502b-0f36-433a-8ef4-c502ad55f8dc)\b'
    $audioUuid = '\b0000(?:1108|110b|111e|184e|1854)-0000-1000-8000-00805f9b34fb\b'
    # Android 17 can annotate either address, before or after the alias arrow.
    $type = '(?:\s*\(\s*(?:Public|Random)\s*\))?'
    $bondRow = "(?i)^\s*(?<connected>\(Connected\)\s+)?(?:(?<address>$mac)$type(?:\s*=>\s*(?<alias>$mac)$type)?|$type\s*=>\s*(?<alias>$mac)$type)(?:\s+(?<details>.*))?$"
    $bonded = @()
    $inBonded = $false
    $inUuids = $false
    $valid = $true
    $count = $null
    foreach ($line in ($BluetoothManagerText -split '\r?\n')) {
        if (!$inBonded) {
            if ($line -match '^(\s*)Bonded devices:\s*(\d+)?\s*$') {
                $inBonded = $true
                $indent = $Matches[1].Length
                if ($Matches[2]) {
                    $count = 0
                    if (![int]::TryParse($Matches[2], [ref]$count)) { $valid = $false; break }
                }
            }
            continue
        }
        if (!$line.Trim()) { continue }
        if ($line.Length - $line.TrimStart().Length -le $indent) { break }
        $row = [regex]::Match($line, $bondRow)
        if ($row.Success) {
            $details = $row.Groups['details'].Value
            $deviceClass = $null
            $bracketedClass = $false
            if ($details -match '^(?:\[\s*(?:CLASSIC|BR/EDR|DUAL|LE|UNKNOWN|\?{4})\s*\]\s*)?(?:(?<bracket>\[)\s*0x(?<class>[0-9a-f]{1,8})\s*\]|0x(?<class>[0-9a-f]{1,8})\b)(?=\s|\[|$)') {
                $deviceClass = [Convert]::ToUInt32($Matches['class'], 16)
                $bracketedClass = $Matches.ContainsKey('bracket')
            }
            $isPhone = $null -ne $deviceClass -and ($deviceClass -band 0x1F00) -eq 0x0200
            # Android 11 can list only the transport and name. Use this to keep a bond, never to authorize unpairing.
            $legacyIphone = $null -eq $deviceClass -and
                $details -match '^\[\s*(?:DUAL|CLASSIC|BR/EDR)\s*\]\s+iPhone\b'
            $isConnected = $row.Groups['connected'].Success -or $details -match '(?:^|\s)\(Connected\)|\b(?:ACL BR/EDR|LE):\s*Y\b'
            $bonded += [pscustomobject]@{
                Address = $row.Groups['address'].Value.ToUpperInvariant()
                Alias = $row.Groups['alias'].Value.ToUpperInvariant()
                Line = $line.Trim()
                IsConnected = $isConnected
                # Android 16's class-only format does not report connection state.
                IsDisconnected = !$isConnected -and (($null -eq $count -and !$bracketedClass -and !$row.Groups['alias'].Success) -or $details -match '\bACL BR/EDR:\s*N\s+LE:\s*N\b')
                IsPhone = $isPhone
                MayBePhone = $isPhone -or $null -eq $deviceClass
                IsAudio = ($null -ne $deviceClass -and ($deviceClass -band 0x1F00) -eq 0x0400) -or $details -match $audioUuid
                IsIphone = $legacyIphone -or $deviceClass -eq 0x7A020C -or ($null -eq $count -and ($isPhone -or $null -eq $deviceClass) -and $details -match $appleUuid)
                IsLegacyIphone = $legacyIphone
            }
            $inUuids = $false
            continue
        }
        # Android 17 prints separate BR/EDR and LE UUID lists for the preceding device.
        if ($bonded.Count -and $line -match '^\s*\[(?:BR/EDR|LE)\s+UUIDs\s*\]\s*(?::|$)') {
            $inUuids = $true
        } elseif (!$inUuids -or $line -notmatch '^\s*(?:[\[, ]*[a-f0-9]{8}-|\]\s*$)') {
            $valid = $false
            break
        }
        if ($line -match $audioUuid) { $bonded[-1].IsAudio = $true }
        if ($bonded[-1].MayBePhone -and $line -match $appleUuid) { $bonded[-1].IsIphone = $true }
    }

    $entry = $null
    $candidates = @()
    if ($address) {
        $address = $address.ToUpperInvariant()
        $candidates = @($bonded | Where-Object { Test-BondEntryMatch $_ $address })
        if ($candidates.Count -eq 1) { $entry = $candidates[0] }
    }
    $phones = @($bonded | Where-Object { $_.IsIphone -and !$_.IsAudio })
    $complete = $inBonded -and $valid -and ($null -eq $count -or $count -eq $bonded.Count)
    return [pscustomobject]@{
        CompanionMac = if ($address -match 'X') { '' } else { $address }
        CompanionName = $companionName
        CompanionEntry = $entry
        CompanionPresent = $candidates.Count -gt 0
        BondedDevices = $bonded
        BondsComplete = $complete
        BluetoothOn = $BluetoothManagerText -match '(?im)^\s*State:\s*(?:STATE_)?ON\s*$'
        HasIphone = $complete -and $phones.Count -gt 0
        IphoneEntries = $phones
    }
}

function Get-CompanionStatus([string]$Wear, [string]$Bt, $Device, $State) {
    if (!$State.BluetoothOn -or !$State.BondsComplete -or !$Wear) { return 'unknown' }
    $mac = '(?:(?:[0-9a-f]{2}|XX):){5}[0-9a-f]{2}'
    $tracked = [regex]::Matches($Bt, '(?im)^[ \t]*Tracked Companion Device:[ \t]*([^\r\n]*)')
    if ($tracked.Count -gt 1) { return 'unknown' }
    $trackedAddress = ''
    if ($tracked.Count -eq 1) {
        $value = $tracked[0].Groups[1].Value.Trim()
        if ($value -match "^($mac)\b") { $trackedAddress = $Matches[1] }
        elseif ($value -notmatch '^(?:null|none|not set)$') { return 'unknown' }
    }
    if ($Device) {
        if ($trackedAddress -and !(Test-BondAddressMatch $trackedAddress $Device.Mac)) {
            # WearConnectivityService and Bluetooth can report opposite sides of one
            # public/BR-EDR pair. Accept this only to keep a uniquely identified iPhone.
            $entry = $State.CompanionEntry
            if (!$entry -or !$entry.IsIphone -or $entry.IsAudio -or !$entry.Address -or !$entry.Alias) { return 'unknown' }
            $trackedBonds = @($State.BondedDevices | Where-Object { Test-BondEntryMatch $_ $trackedAddress })
            if ($trackedBonds.Count -ne 1 -or ![object]::ReferenceEquals($trackedBonds[0], $entry)) { return 'unknown' }
            $wearPrimary = Test-BondAddressMatch $entry.Address $Device.Mac
            $trackedPrimary = Test-BondAddressMatch $entry.Address $trackedAddress
            if ($wearPrimary -eq $trackedPrimary -or
                $wearPrimary -eq (Test-BondAddressMatch $entry.Alias $Device.Mac) -or
                $trackedPrimary -eq (Test-BondAddressMatch $entry.Alias $trackedAddress)) { return 'unknown' }
            return 'iphone'
        }
        if ($State.CompanionEntry -and $State.CompanionEntry.IsIphone -and !$State.CompanionEntry.IsAudio) { return 'iphone' }
        if ($Device.OS -eq 'Android') {
            if (!$State.CompanionPresent) { return 'android-unbonded' }
            return 'android'
        }
        return 'unknown'
    }

    $addresses = [regex]::Matches($Wear, '(?im)^[ \t]*Companion address[ \t]*[:=][ \t]*([^\r\n]*)')
    $proxies = [regex]::Matches($Wear, '(?im)^[ \t]*Companion proxy[ \t]*\[([^\]\r\n]*)\]')
    if ($addresses.Count -gt 1 -or $proxies.Count -gt 1) { return 'unknown' }
    # Some legacy dumps report the address without an OS type (or redact it on user builds while showing Companion proxy).
    if ($State.CompanionEntry -and $State.CompanionEntry.IsLegacyIphone -and !$State.CompanionEntry.IsAudio -and $addresses.Count -eq 1) {
        $addrVal = $addresses[0].Groups[1].Value.Trim()
        $legacyAddress = ''
        if ($addrVal -match "^($mac)\b") {
            $legacyAddress = $Matches[1]
        } elseif ($addrVal -match '^<redacted>(?:\s|$)' -and $proxies.Count -eq 1 -and $proxies[0].Groups[1].Value.Trim() -match "^($mac)$") {
            $legacyAddress = $Matches[1]
        }
        if ($legacyAddress -and (Test-BondEntryMatch $State.CompanionEntry $legacyAddress) -and
            (!$trackedAddress -or (Test-BondAddressMatch $legacyAddress $trackedAddress)) -and
            (!$proxies.Count -or (Test-BondAddressMatch $legacyAddress $proxies[0].Groups[1].Value.Trim()))) {
            return 'iphone'
        }
    }
    $unassigned = '^(?:null|none|not set|00:00:00:00:00:00)\s*(?:$|Companion\b)'
    if ($addresses.Count -and $addresses[0].Groups[1].Value.Trim() -notmatch $unassigned) { return 'unknown' }
    if ($proxies.Count -and $proxies[0].Groups[1].Value.Trim() -notmatch $unassigned) { return 'unknown' }
    if ($trackedAddress) {
        $matches = @($State.BondedDevices | Where-Object { Test-BondEntryMatch $_ $trackedAddress })
        if ($matches.Count -eq 1 -and $matches[0].IsIphone -and !$matches[0].IsAudio) { return 'iphone' }
        return 'unknown'
    }
    if ($addresses.Count -or $proxies.Count) { return 'none' }
    if ($tracked.Count -and $Wear -match '(?im)^\s*Server status\s*[:=]') { return 'none' }
    return 'unknown'
}

function Test-OldAndroid($Device, [string]$Bt) {
    if (!$Device -or $Device.OS -ne 'Android' -or !$Device.Name -or $Device.Name -match 'iPhone|^null$|^unknown$') { return $false }
    $state = Parse-WatchCompanionState ("Companion address=" + $Device.Mac) $Bt
    $target = $state.CompanionEntry
    if (!$state.BluetoothOn -or !$state.BondsComplete -or
        @($state.IphoneEntries | Where-Object { !$_.IsLegacyIphone }).Count -eq 0 -or !$target -or
        !$target.IsPhone -or $target.IsAudio -or $target.IsIphone -or $target.Line -match 'iPhone' -or
        $Device.Connection -in @('connected','unknown')) { return $false }
    # The alias can establish presence but is not the address the unpair helper uses.
    return (Test-BondAddressMatch $target.Address $Device.Mac) -and !$target.IsConnected -and
        ($target.IsDisconnected -or $Device.Connection -eq 'disconnected')
}

function Test-OtherBondsKept($Before, $After, [string]$RemovedMac = '') {
    $verified = @()
    foreach ($bond in $Before.BondedDevices) {
        if ($RemovedMac -and (Test-BondEntryMatch $bond $RemovedMac)) { continue }
        $address = if ($bond.Address) { $bond.Address } else { $bond.Alias }
        $original = @($Before.BondedDevices | Where-Object { Test-BondEntryMatch $_ $address })
        $kept = @($After.BondedDevices | Where-Object { Test-BondEntryMatch $_ $address })
        if ($original.Count -ne 1 -or $kept.Count -ne 1 -or
            ($bond.IsIphone -and (!$kept[0].IsIphone -or $kept[0].IsAudio))) { return $false }
        $verifiedAddress = $kept[0].Address + '=>' + $kept[0].Alias
        if ($verifiedAddress -in $verified) { return $false }
        $verified += $verifiedAddress
    }
    return $true
}

function Invoke-BluetoothCycleAfterUnpair($Before, [string]$ExpectedOsMode) {
    Write-Host '  Waiting 5 seconds for the bond change to be saved...'
    Start-Sleep -Seconds 5
    Assert-Watch
    Write-Host '  Restarting Bluetooth on the watch. Keep Wi-Fi connected.'
    # Keep both toggles in one remote shell and attempt to re-enable Bluetooth even if disabling fails.
    $cycle = 'status=0; cmd bluetooth_manager disable || status=1; cmd bluetooth_manager wait-for-state:STATE_OFF || status=1; sleep 2; cmd bluetooth_manager enable || status=1; cmd bluetooth_manager wait-for-state:STATE_ON || status=1; sleep 3; sync || status=1; exit $status'
    try {
        $out = Invoke-WatchCmd @('shell',$cycle) 60000
        if ($out -match '(?im)unknown command|timed out|timeout waiting|failed|exception|permission denied') { throw 'Bluetooth state not confirmed.' }
    } catch {
        try {
            Assert-Watch
            $null = Invoke-WatchCmd @('shell','cmd','bluetooth_manager','enable') 10000
        } catch {}
        throw 'Bluetooth restart not verified. Check Bluetooth is on and review pairings. No watch reboot requested.'
    }
    Assert-Watch
    Write-Host '  Checking SysProxy settings again after Bluetooth restart...'
    $proxy = Set-VerifiedProxySettings $ExpectedOsMode
    if ($proxy.Changed) { $null = Invoke-WatchCmd @('shell','sync') 15000 }
    for ($i = 1; $i -le 4; $i++) {
        $bt = Invoke-WatchCmd @('shell','dumpsys','bluetooth_manager') 15000
        $after = Parse-WatchCompanionState '' $bt
        $old = @($after.BondedDevices | Where-Object { Test-BondEntryMatch $_ $Before.CompanionMac })
        if ($after.BluetoothOn -and $after.BondsComplete -and $old.Count -eq 0) {
            if (Test-OtherBondsKept $Before $after $Before.CompanionMac) {
                Write-Host '  [OK] Old Android bond gone. The other pairings are still listed.' -ForegroundColor Green
                return
            }
        }
        if ($i -lt 4) {
            Write-Host ("  Waiting for Bluetooth pairings to reload ($i/4)...")
            Start-Sleep -Seconds 2
        }
    }
    if (!$after.BluetoothOn -or !$after.BondsComplete) { throw 'Bluetooth bond list not confirmed. No watch reboot requested.' }
    if ($old.Count) { throw 'Old Android bond still visible. No watch reboot requested.' }
    throw 'Could not verify the original iPhone and accessory pairings after Bluetooth restart. No watch reboot requested.'
}

function Get-GattState([string]$Bt, [string]$Wcs = '') {
    if ($Bt -match '(?im)\bService\s+3675c0ff-21a6-4f96-9984-09d4f10c64f9,?\s+started\s*[:=]?\s*true\b') { return 'started' }
    if ($Bt -match '(?im)\bService\s+[\da-f-]{36},?\s+started\s*[:=]?\s*(?:true|false)\b') { return 'not running in the GATT list' }
    if ($Wcs) {
        if ($Wcs -match '(?im)\bServer status\s*[:=]\s*Started\b') { return 'started (WearConnectivityService)' }
        if ($Wcs -match '(?im)\bServer status\s*[:=]\s*Stopped\b') { return 'stopped (WearConnectivityService)' }
    }
    return 'unconfirmed (GATT list unavailable)'
}

function Remove-OldAndroid($Device, [string]$ExpectedOsMode) {
    Assert-Watch
    $wear = Get-WearConnectivityDump
    $current = Get-Companion $wear
    $bt = Invoke-WatchCmd @('shell','dumpsys','bluetooth_manager') 15000
    $before = Parse-WatchCompanionState $wear $bt
    if ((Get-CompanionStatus $wear $bt $current $before) -ne 'android' -or
        !(Test-OldAndroid $current $bt) -or $current.Mac -ne $Device.Mac -or $current.Name -ne $Device.Name) {
        throw 'Companion changed or no longer eligible. Removal cancelled.'
    }
    $payload = [regex]::Match([IO.File]::ReadAllText($env:selfBat),'(?ms)^###BOND_JAR_BEGIN###\r?\n(.*?)\r?\n###BOND_JAR_END###')
    $jar = [Convert]::FromBase64String($payload.Groups[1].Value)
    $sha = [Security.Cryptography.SHA256]::Create()
    try { $digest = [BitConverter]::ToString($sha.ComputeHash($jar)).Replace('-','') } finally { $sha.Dispose() }
    if (!$payload.Success -or $digest -ne '14C03DA173FA8F94F149CF5213DC30A1E8F21B901CEDD1D876CA78C2FFDB4483') { throw 'Embedded helper checksum failed.' }
    $file = 'loxis-' + [guid]::NewGuid().ToString('N') + '.jar'
    $localFile = Join-Path ([IO.Path]::GetTempPath()) $file
    $remoteFile = '/data/local/tmp/' + $file
    try {
        [IO.File]::WriteAllBytes($localFile,$jar)
        $null = Invoke-WatchCmd @('push',$localFile,$remoteFile) 15000
        $null = Invoke-WatchCmd @('shell','chmod','444',$remoteFile)
        Write-Host '  Waiting for Bluetooth to confirm the selected removal...'
        Assert-Watch
        $result = Invoke-WatchCmd @('shell',("CLASSPATH=" + $remoteFile),'app_process','/system/bin','Unpair',$Device.Mac) 21000
        $accepted = '(?im)^removeBond\(' + [regex]::Escape($Device.Mac) + '\)\s*->\s*true\s*$'
        if ($result -notmatch $accepted) {
            throw 'Unpair unsupported, blocked or unverified. Check Bluetooth before retrying. No restart requested.'
        }
        Write-Host '  [OK] Unpair request accepted. Verifying saved changes...' -ForegroundColor Green
    } finally {
        try { $null = Invoke-WatchCmd @('shell','rm','-f',$remoteFile) 4000 } catch {
            Write-Host '  Temporary helper cleanup not confirmed.' -ForegroundColor Yellow
        }
        if ([IO.File]::Exists($localFile)) { [IO.File]::Delete($localFile) }
    }
    Invoke-BluetoothCycleAfterUnpair $before $ExpectedOsMode
    return $before
}

function Set-VerifiedProxySettings([string]$ExpectedOsMode) {
    $runtimeKey = 'wear_connectivity_runtime_type'
    $forceKey = 'wear_sysproxy_force_ble_mode'
    $runtime = Get-GlobalValue $runtimeKey
    $force = Get-GlobalValue $forceKey
    $osKey = 'paired_device_os_type'
    $osMode = Get-GlobalValue $osKey
    $osModeLabel = switch ($osMode) {
        '1' { '1 (Android mode for Gemini)' }
        '2' { '2 (iOS)' }
        default { $osMode }
    }
    Write-Host ("  Runtime = $runtime     Force BLE = $force     Wear OS mode = $osModeLabel")
    if ($osMode -ne $ExpectedOsMode) { $null = Invoke-WatchCmd @('shell','settings','put','global',$osKey,$ExpectedOsMode) }
    if ($force -ne '1') { $null = Invoke-WatchCmd @('shell','settings','put','global',$forceKey,'1') }
    if ($runtime -ne '3') { $null = Invoke-WatchCmd @('shell','settings','put','global',$runtimeKey,'3') }
    if ((Get-GlobalValue $runtimeKey) -ne '3' -or (Get-GlobalValue $forceKey) -ne '1' -or
        (Get-GlobalValue $osKey) -ne $ExpectedOsMode) { throw 'Could not verify Runtime, Force BLE and Wear OS mode. Run --repair.' }
    Write-Host "  [OK] Runtime = 3, Force BLE = 1 and Wear OS mode = $ExpectedOsMode verified." -ForegroundColor Green
    return [pscustomobject]@{
        Changed       = ($runtime -ne '3' -or $force -ne '1' -or $osMode -ne $ExpectedOsMode)
        RuntimeBefore = $runtime
        ForceBefore   = $force
        OsMode        = $osMode
    }
}

function Assert-PrivateState([string]$Path, [string]$Mode) {
    if (([IO.File]::GetAttributes($Path) -band [IO.FileAttributes]::ReparsePoint) -or
        [int][IO.File]::GetUnixFileMode($Path) -ne [Convert]::ToInt32($Mode,8)) {
        throw "Expected a private, non-linked path with mode $Mode at $Path."
    }
}

function Get-PendingPath([string]$Serial) {
    if ($IsLinux -or $IsMacOS) {
        $folder = Join-Path $env:HOME '.loxis-watch'
        $null = [IO.Directory]::CreateDirectory($folder,[IO.UnixFileMode]'UserRead,UserWrite,UserExecute')
        Assert-PrivateState $folder '0700'
    } else {
        $folder = Join-Path $env:LOCALAPPDATA 'Loxis\WatchSetup'
    }
    if ($Serial -notmatch '^[a-zA-Z0-9._-]+$' -or $Serial -in @('unknown','null') -or $Serial -match '^0+$') {
        if ([IO.Directory]::Exists($folder) -and [IO.Directory]::GetFiles($folder,'*.pending').Length) {
            throw 'A restart is pending verification. Reconnect with the watch serial available.'
        }
        return ''
    }
    $sha = [Security.Cryptography.SHA256]::Create()
    try { $id = [BitConverter]::ToString($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($Serial))).Replace('-','') }
    finally { $sha.Dispose() }
    return (Join-Path $folder ($id + '.pending'))
}

function Save-PendingRestart($Path, $Before, $OldAddress) {
    if (!$Path -or $script:watchBoot -like 'transport-*') { throw 'Cannot verify watch identity across a restart. Restart manually and check pairings.' }
    $record = @{
        Boot = $script:watchBoot
        Old = $OldAddress
        BondedDevices = @($Before.BondedDevices | Select-Object Address,Alias,IsIphone)
    } | ConvertTo-Json -Depth 4 -Compress
    $data = [Text.Encoding]::UTF8.GetBytes($record)
    if (!($IsLinux -or $IsMacOS)) {
        Add-Type -AssemblyName System.Security
        $data = [Security.Cryptography.ProtectedData]::Protect($data,$null,'CurrentUser')
        $null = [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($Path))
    }
    $temp = $Path + '.' + [Guid]::NewGuid().ToString('N') + '.tmp'
    try {
        if ($IsLinux -or $IsMacOS) {
            $options = [IO.FileStreamOptions]::new()
            $options.Mode = 'CreateNew'
            $options.Access = 'Write'
            $options.Share = 'None'
            $options.UnixCreateMode = [IO.UnixFileMode]'UserRead,UserWrite'
            $stream = [IO.File]::Open($temp,$options)
        } else {
            $stream = [IO.File]::Open($temp,'CreateNew','Write','None')
        }
        try {
            if ($IsLinux -or $IsMacOS) { Assert-PrivateState $temp '0600' }
            $stream.Write($data,0,$data.Length)
            $stream.Flush($true)
        } finally {
            $stream.Dispose()
        }
        [IO.File]::Move($temp,$Path)
    } finally {
        [IO.File]::Delete($temp)
    }
}

function Read-PendingRestart($Path) {
    if (!$Path -or !(Test-Path -LiteralPath $Path)) { return $null }
    if ($IsLinux -or $IsMacOS) {
        Assert-PrivateState $Path '0600'
        $data = [IO.File]::ReadAllBytes($Path)
    } else {
        Add-Type -AssemblyName System.Security
        $data = [Security.Cryptography.ProtectedData]::Unprotect([IO.File]::ReadAllBytes($Path),$null,'CurrentUser')
    }
    $record = [Text.Encoding]::UTF8.GetString($data) | ConvertFrom-Json
    if (!$record.Boot -or $script:watchBoot -like 'transport-*' -or $script:watchBoot -eq $record.Boot -or
        (Invoke-WatchCmd @('shell','getprop','sys.boot_completed')) -ne '1') {
        throw 'Restart still pending. Restart the watch normally, unlock it and run --repair.'
    }
    Write-Host '  Resuming pairing checks after restart on this watch.'
    return $record
}

function Restart-WatchAndVerifyIdentity($hardwareSerial) {
    Assert-Watch
    $bootBefore = $script:watchBoot
    if ((Invoke-WatchCmd @('shell','getprop','ro.serialno')) -cne $hardwareSerial) { throw 'Watch identity changed before restart.' }
    $null = Invoke-WatchCmd @('reboot') 8000
    Write-Host '  Restart requested. Waiting for the same watch to return over ADB.'
    for ($attempt = 1; $attempt -le 12; $attempt++) {
        Start-Sleep -Seconds 5
        $bootAfter = ''
        try { $bootAfter = Invoke-WatchCmd @('shell','cat','/proc/sys/kernel/random/boot_id') 3000 } catch {
            if (Test-LoxisAddress $env:watchSerial) {
                $null = Invoke-LoxisAdb @('connect',$env:watchSerial) 3000
            }
            continue
        }
        if ($bootAfter -eq $bootBefore -or $bootAfter -notmatch '^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$') { continue }
        $currentSerial = ''
        try { $currentSerial = Invoke-WatchCmd @('shell','getprop','ro.serialno') 3000 } catch { continue }
        if (!$currentSerial) { continue }
        if ($currentSerial -cne $hardwareSerial) { throw 'ADB endpoint now belongs to a different device. Reconnect to the intended watch and run --repair.' }
        try { $ready = Invoke-WatchCmd @('shell','getprop','sys.boot_completed') 3000 } catch { continue }
        if ($ready -ne '1') { continue }
        $script:watchBoot = $bootAfter
        Assert-Watch
        return
    }
    $resumeCommand = if ($IsLinux -or $IsMacOS) { 'bash setup-watch.sh' } else { 'setup-watch.bat' }
    if ($env:probeMode -eq 'repair') { $resumeCommand += ' --repair' }
    throw "Restart requested, but setup is pending verification. Unlock the watch and run $resumeCommand with the current wireless debugging IP:port."
}

if ($env:probeMode -in @('prepare','repair')) {
    try {
        $preparingInstall = $env:probeMode -eq 'prepare'
        Assert-Watch
        $hardwareSerial = Invoke-WatchCmd @('shell','getprop','ro.serialno')
        if ($env:LOXIS_SETUP_FRONTEND -eq 'unix' -and $env:LOXIS_EXPECTED_WATCH_SERIAL -and
            $hardwareSerial -cne $env:LOXIS_EXPECTED_WATCH_SERIAL) {
            throw 'ADB now points to a different watch. Reconnect to the intended watch before continuing.'
        }
        $pendingPath = Get-PendingPath $hardwareSerial
        $pending = Read-PendingRestart $pendingPath
        $pkgPath = Invoke-LoxisAdb @('-s',$env:watchSerial,'shell','pm','path','com.loxis.wear') 4000
        if ($pkgPath.Code -eq 0 -and $pkgPath.Text -match '(?im)^\s*package:') {
            try {
                $null = Invoke-WatchCmd @('shell','pm','grant','com.loxis.wear','android.permission.WRITE_SECURE_SETTINGS') 6000
                $package = Invoke-WatchCmd @('shell','dumpsys','package','com.loxis.wear') 12000
                if ($package -notmatch '(?m)^\s*android\.permission\.WRITE_SECURE_SETTINGS:\s*granted=true\b') { throw 'Grant not confirmed.' }
                Write-Host '  [OK] WRITE_SECURE_SETTINGS verified for Loxis.' -ForegroundColor Green
            } catch {
                Write-Host '  [WARN] Could not verify WRITE_SECURE_SETTINGS. Loxis needs this permission to update the SysProxy PSM.' -ForegroundColor Yellow
            }
        }
        $sdk = Invoke-LoxisAdb @('-s',$env:watchSerial,'shell','getprop','ro.build.version.sdk') 4000
        if ($sdk.Code -ne 0 -or $sdk.Text -notmatch '^\d+$') { throw 'Cannot determine the watch Android API level.' }
        $settingsPsm = [int]$sdk.Text -ge 37
        $expectedOsMode = if ([int]$sdk.Text -le 30) { '2' } else { '1' }
        # Keep the companion identity reported before changing the OS mode.
        $originalWcs = Get-WearConnectivityDump
        $proxyRes = Set-VerifiedProxySettings $expectedOsMode
        if ($proxyRes.Changed) { Start-Sleep -Milliseconds 1500 }
        $bt = Invoke-WatchCmd @('shell','dumpsys','bluetooth_manager') 15000
        $wcs = if ($proxyRes.Changed) { Get-WearConnectivityDump } else { $originalWcs }
        if (!$settingsPsm -and $proxyRes.Changed -and (Get-GattState $bt $wcs) -notlike 'started*') {
            Start-Sleep -Seconds 2
            $bt = Invoke-WatchCmd @('shell','dumpsys','bluetooth_manager') 15000
            $wcs = Get-WearConnectivityDump
        }
        $gatt = Get-GattState $bt $wcs
        Write-Host ("  Local SysProxy service 3675C0FF: $gatt")
        $companionDump = if ($proxyRes.OsMode -ne $expectedOsMode) { $originalWcs } else { $wcs }
        $device = Get-Companion $companionDump
        $bondState = Parse-WatchCompanionState $companionDump $bt
        $status = Get-CompanionStatus $companionDump $bt $device $bondState
        $restart = $false
        $before = $bondState
        $oldAddress = ''
        if ($pending) {
            $before = $pending
            $oldAddress = $pending.Old
            $restart = $true
        } else {
            switch ($status) {
                'android' {
                    if (!(Test-OldAndroid $device $bt)) {
                        throw 'Android companion is still bonded. Disconnect the old Android device and pair the iPhone before running --repair. No pairings were changed.'
                    }
                    Write-Host ''
                    Write-Host ('  Selected watch: ' + $env:watchAddr)
                    Write-Host ('  Disconnected Android companion: ' + $device.Name + '  ' + $device.Mac) -ForegroundColor Yellow
                    Write-Host '  Only if this is your OLD Android device, type FORGET to remove its bond,'
                    Write-Host '  restart Bluetooth, and reboot the watch. To use that device again, pair it again.'
                    Write-Host '  Press Enter to keep all pairings and leave setup pending.'
                    if ((Read-LoxisLine 'FORGET or Enter') -cne 'FORGET') {
                        throw 'Old Android companion is still present. All pairings were kept. Run --repair to continue.'
                    }
                    if (!$pendingPath -or $script:watchBoot -like 'transport-*') { throw 'Cannot verify the same watch after restart. Pairings kept.' }
                    $before = Remove-OldAndroid $device $expectedOsMode
                    $oldAddress = $device.Mac
                    $restart = $true
                }
                'android-unbonded' {
                    if (!$bondState.HasIphone) { throw 'Old Android registration remains. Pair the iPhone and run --repair.' }
                    $oldAddress = $device.Mac
                    Write-Host '  Old Android bond is gone. Restart normally to clear its Wear OS registration.'
                    if ((Read-LoxisLine 'R to restart or Enter to leave setup pending') -ne 'R') {
                        throw 'Old Android registration is still present. Run --repair to continue.'
                    }
                    $restart = $true
                }
                'iphone' { Write-Host '  [OK] The registered companion is the paired iPhone.' -ForegroundColor Green }
                'none' { Write-Host '  [OK] No old companion is registered.' -ForegroundColor Green }
                default { throw 'Cannot verify the companion or Bluetooth bonds. Check that Bluetooth is enabled and rerun --repair. No pairings were changed.' }
            }
            if (!$preparingInstall -and !$restart -and $gatt -notlike 'started*' -and !$settingsPsm) {
                Write-Host '  SysProxy service is not confirmed. Press R to restart normally or Enter to finish.'
                $restart = (Read-LoxisLine 'Choice') -eq 'R'
            } elseif (!$preparingInstall -and !$restart -and $settingsPsm) {
                Write-Host '  On Android 17+, open Loxis on the watch to receive the SysProxy PSM over BLE.'
            }
        }
        if ($restart) {
            if (!$pending) {
                Assert-Watch
                Save-PendingRestart $pendingPath $before $oldAddress
                Restart-WatchAndVerifyIdentity $hardwareSerial
            }
            $null = Set-VerifiedProxySettings $expectedOsMode
            for ($attempt = 1; $attempt -le 4; $attempt++) {
                Assert-Watch
                $status = 'unknown'
                try {
                    $bt = Invoke-WatchCmd @('shell','dumpsys','bluetooth_manager') 15000
                    $wcs = Get-WearConnectivityDump
                    $device = Get-Companion $wcs
                    $bondState = Parse-WatchCompanionState $wcs $bt
                    $status = Get-CompanionStatus $wcs $bt $device $bondState
                } catch {}
                if ($status -in @('iphone','none')) { break }
                if ($attempt -lt 4) { Start-Sleep -Seconds 2 }
            }
            if ($status -notin @('iphone','none')) { throw 'Could not verify that the old companion registration is gone after restart. Run --repair.' }
            if ($oldAddress -and @($bondState.BondedDevices | Where-Object { Test-BondEntryMatch $_ $oldAddress }).Count) {
                throw 'Old Android bond is still listed after restart. Run --repair.'
            }
            if (!(Test-OtherBondsKept $before $bondState $oldAddress)) {
                throw 'Could not confirm the original iPhone and accessory pairings after restart. Check the watch and run --repair.'
            }
            Write-Host '  [OK] Companion and Bluetooth pairings checked after restart.' -ForegroundColor Green
        }
        Assert-Watch
        if ((Get-GlobalValue 'wear_connectivity_runtime_type') -ne '3' -or
            (Get-GlobalValue 'wear_sysproxy_force_ble_mode') -ne '1' -or
            (Get-GlobalValue 'paired_device_os_type') -ne $expectedOsMode) {
            throw 'Runtime, Force BLE or Wear OS mode changed during setup. Run --repair.'
        }
        if ($restart) { Remove-Item -LiteralPath $pendingPath -Force }
        Write-Host "  [OK] Setup verified. Runtime = 3, Force BLE = 1, Wear OS mode = $expectedOsMode, and no old Android companion." -ForegroundColor Green
        if ($restart -and $bondState.HasIphone) {
            Write-Host '  If the iPhone does not reconnect, open Settings > Bluetooth and turn Bluetooth off, then on.'
        }
        if (!$preparingInstall) {
            Write-Host '  Open Loxis on the watch, then retry SysProxy on the iPhone.'
            Write-Host '  Confirm the bridge on the iPhone. Local settings alone do not prove traffic.'
        }
        exit 0
    } catch {
        Write-Host ('  [FAIL] ' + $_.Exception.Message) -ForegroundColor Red
        exit 1
    }
}

function Save-LoxisSelection {
    param([string]$Action,[string]$Address)
    [IO.File]::WriteAllText($env:discoverFile, ($Action + '=' + $Address), [Text.Encoding]::ASCII)
}

if ($env:probeMode -in @('discover','pair')) {
    $pairMode = ($env:probeMode -eq 'pair' -and !$env:checkOnly)
    $rescan = $true
    while ($true) {
        if ($pairMode) {
            Write-Host ''
            Write-Host '  Pair this PC' -ForegroundColor Cyan
            Write-Host '  Open "Pair new device" on the watch.'
            Write-Host '  Enter its IP:port first. ADB will ask for the code next.'
            Write-Host '  [B] Back    [Q] Quit'
            $answer = Read-LoxisLine 'Pairing IP:port'
            if ($answer -eq 'Q') { exit 0 }
            if ($answer -eq 'B' -or !$answer) { $pairMode = $false; continue }
            if ($answer -match '^[0-9]{6}$') {
                Write-Host '  That looks like a code. Enter the pairing address first.' -ForegroundColor Yellow
                continue
            }
            if (!(Test-LoxisAddress $answer)) {
                Write-Host '  Expected an address like 192.168.1.50:40891.' -ForegroundColor Yellow
                continue
            }
            Save-LoxisSelection 'PAIR' $answer
            exit 0
        }

        if ($rescan) {
            Write-Host '  Looking for Wireless debugging addresses...'
            $timer = [Diagnostics.Stopwatch]::StartNew()
            do {
                $result = Invoke-LoxisAdb @('mdns','services') 2000
                $candidates = @(Get-LoxisServices $result.Text |
                    Select-Object -ExpandProperty Address -Unique |
                    Where-Object { (Test-LoxisAddress $_) -and $_ -ne $env:pairAddr } |
                    Sort-Object | Select-Object -First 9)
                if ($candidates.Count -or $result.Code -ne 0) { break }
                Start-Sleep -Milliseconds 400
            } while ($timer.ElapsedMilliseconds -lt 3900)
            $rescan = $false
        }
        Write-Host ''
        Write-Host '  Connect to watch' -ForegroundColor Cyan
        if ($candidates.Count) {
            Write-Host '  Match both IP and port on the main Wireless debugging screen.'
            Write-Host ''
            for ($i = 0; $i -lt $candidates.Count; $i++) {
                Write-Host ('  [{0}]  {1}' -f ($i+1),$candidates[$i]) -ForegroundColor White
            }
            Write-Host ''
        } else {
            Write-Host '  No addresses found. Enter the IP:port shown on your watch.'
        }
        if (!$env:checkOnly) { Write-Host '  [P] Pair this PC for the first time' }
        Write-Host '  [R] Rescan    [Q] Quit'
        if ($candidates.Count) {
            Write-Host '  Type a list number or the full IP:port, then press Enter.'
            $answer = Read-LoxisLine 'Number or IP:port'
        } else {
            $answer = Read-LoxisLine 'Connection IP:port'
        }
        if ($answer -eq 'Q') { exit 0 }
        if ($answer -eq 'R') { $rescan = $true; continue }
        if (!$env:checkOnly -and $answer -eq 'P') { $pairMode = $true; continue }
        if ($answer -match '^[1-9]$' -and [int]$answer -le $candidates.Count) {
            $answer = $candidates[([int]$answer - 1)]
        }
        if ($answer -match '^[0-9]{6}$') {
            Write-Host '  A pairing code does not go here.' -ForegroundColor Yellow
            if (!$env:checkOnly) { Write-Host '  Choose P and enter the pairing IP:port before the code.' }
            continue
        }
        if (!(Test-LoxisAddress $answer)) {
            Write-Host '  Use the full address, for example 192.168.1.50:40891.' -ForegroundColor Yellow
            continue
        }
        Save-LoxisSelection 'CONNECT' $answer
        exit 0
    }
}

function Find-LoxisTransport {
    param([string]$Endpoint, [string]$DeviceList, [string]$Services)
    $known = @($Endpoint)
    $records = @(Get-LoxisServices $Services)
    foreach ($record in $records) {
        if ($record.Address -ne $Endpoint -or $record.Name -notmatch '^[A-Za-z0-9_.-]+(?: \([0-9]+\))?$') { continue }
        if ($records | Where-Object { $_.Name -eq $record.Name -and $_.Address -ne $Endpoint }) { continue }
        $known += $record.Name + '._adb-tls-connect._tcp'
    }
    foreach ($line in ($DeviceList -split '\r?\n')) {
        if ($line -match '^([A-Za-z0-9_.:-]+(?: \([0-9]+\)\._adb-tls-connect\._tcp\.?)?)\s+(device|offline|unauthorized)\s*$') {
            $serial = $Matches[1]
            $state = $Matches[2]
            if ($known -contains $serial.TrimEnd('.')) {
                [pscustomobject]@{ Serial = $serial; State = $state }
            }
        }
    }
}

$endpoint = $env:watchAddr
if (!(Test-LoxisAddress $endpoint)) {
    Write-Host '  Enter the watch connection IPv4 address and port.'
    exit 1
}
$inventory = Invoke-LoxisAdb @('devices') 1500
$services = Invoke-LoxisAdb @('mdns', 'services') 1200
$online = @(Find-LoxisTransport $endpoint $inventory.Text $services.Text | Where-Object State -eq 'device')
if ($online.Count) {
    $attempt = [pscustomobject]@{ Text = 'Already connected. Checking device type.' }
} else {
    $attempt = Invoke-LoxisAdb @('connect', $endpoint) 5500
}
if ($attempt.Text) { Write-Host ('  ADB: ' + $attempt.Text) }
$deadline = [DateTime]::UtcNow.AddSeconds(9)
$lastState = ''
do {
    $inventory = Invoke-LoxisAdb @('devices') 1500
    $services = Invoke-LoxisAdb @('mdns', 'services') 1200
    $matchesAtEndpoint = @(Find-LoxisTransport $endpoint $inventory.Text $services.Text)
    $ready = @($matchesAtEndpoint | Where-Object State -eq 'device')
    $target = $ready | Where-Object Serial -eq $endpoint | Select-Object -First 1
    if (-not $target -and $ready.Count -eq 1) { $target = $ready[0] }
    if ($target) {
        $features = Invoke-LoxisAdb @('-s', $target.Serial, 'shell', 'pm', 'list', 'features') 2500
        if ($features.Code -eq 0 -and $features.Text -match '(?m)^\s*feature:android\.hardware\.type\.watch\s*$') {
            [IO.File]::WriteAllText($env:connectFile, ('TARGET=' + $target.Serial + [Environment]::NewLine), (New-Object System.Text.UTF8Encoding($false)))
            exit 0
        }
        if ($features.Code -eq 0) {
            Write-Host '  [FAIL] This ADB target did not identify itself as a watch. No install was started.'
            exit 1
        }
        $lastState = 'feature query failed'
    } elseif ($ready.Count -gt 1) {
        Write-Host '  [FAIL] More than one ADB transport matches this address. No install was started.'
        exit 1
    } elseif ($matchesAtEndpoint.Count) {
        $lastState = ($matchesAtEndpoint.State | Sort-Object -Unique) -join ', '
    }

    if (-not $ready.Count -and ($lastState -eq 'unauthorized' -or $attempt.Text -match '10060|10061|refused|unreachable|failed to authenticate')) { break }
    Start-Sleep -Milliseconds 400
} while ([DateTime]::UtcNow -lt $deadline)

if ($lastState) { Write-Host ('  Last ADB state: ' + $lastState) }
if ($lastState -eq 'unauthorized') {
    Write-Host '  Check the authorization prompt on the watch and verify this PC is paired.'
} elseif ($attempt.Text -match '(?i)10061|refused') {
    Write-Host '  Connection refused. Re-read the connection port on the main Wireless debugging screen.'
} elseif ($attempt.Text -match '(?i)10060|timed out|no route|unreachable') {
    Write-Host '  No response. Wake the watch, check Wi-Fi and confirm Wireless debugging is on. An advertised port can be out of date.'
} elseif ($lastState -match 'unauthorized' -or $attempt.Text -match '(?i)authenticat|unauthorized|pairing') {
    Write-Host '  Authorization failed. Try pairing again with the current pairing code if this PC is no longer listed.'
} else {
    Write-Host '  No verified watch reached device state. Recheck the main connection screen or pair this PC again.'
}
exit 1
###PS_CONNECT_END###

###PS_WATCHINFO_BEGIN###
$ErrorActionPreference = "SilentlyContinue"
$adb = $env:adbPath
$watchSerial = $env:watchSerial
if ([string]::IsNullOrWhiteSpace($watchSerial)) { exit 1 }
$outFile = $env:watchInfoFile
$pkgOut = (& $adb -s $watchSerial shell "dumpsys package com.loxis.wear" 2>&1) -join "`n"
$lines = @()
if ($pkgOut -match 'versionName=([^\s\r\n]+)') {
    $vName = $Matches[1]
    if ($pkgOut -match 'versionCode=(\d+)') {
        $vCode = $Matches[1]
        $lines += "INSTALLED_VER=$vName"
        $lines += "INSTALLED_CODE=$vCode"
    }
    $listeners = (& $adb -s $watchSerial shell "settings get secure enabled_notification_listeners" 2>&1) -join ""
    $a11y = (& $adb -s $watchSerial shell "settings get secure enabled_accessibility_services" 2>&1) -join ""
    if ($listeners -match 'com\.loxis\.wear' -or $a11y -match 'com\.loxis\.wear') {
        $lines += "FULL_ALREADY=1"
    } else {
        $lines += "FULL_ALREADY=0"
    }
}
if ($lines.Count -gt 0 -and -not [string]::IsNullOrEmpty($outFile)) {
    [IO.File]::WriteAllLines($outFile, $lines, (New-Object System.Text.UTF8Encoding($false)))
}
exit 0
###PS_WATCHINFO_END###

###BOND_JAR_BEGIN###
UEsDBBQACAgIAAAAIQAAAAAAAAAAAAAAAAALAAkAY2xhc3Nlcy5kZXhVVAUAAQAAAACFll1sHNUV
x8987Ox6dm2PnTVNNm6yWYfEaWOv7XgTf8QhsRNEpM2HmjSlRIo6u3NtT7I7s9kZb51CQqiiVgKJ
B4QAKbSVKhAgIRBSxCu8wQNI9AHlgVRKi/rAC0+Foj60/d+P9XqBto5/OXfOPefcc869M74eW7cn
DpTok75ff/ni8N23f/71W9kvPtr6kzfu/eGfrzeOvn8vTdQgovUL04OkfrZCd4Kk/gfglkY0AHkf
Er/0pk70AOQdXT57BtGjKdhBtizEAk+AJ8FvwLPgJXAb/B78EbwG3gTvgntASxLtBYvgZyACT4Pf
gTvgQ3AP/AOksdZesABOg4vgEqgABnxwHTwHXgPvgI/Bp+A++Bv4BvT1EOXBPlACx8A5cAmsgGvg
GfA8eAW8Bz4AfwJ3wZ/BX8FX4F/AttEvMALGwDRYACiP0FLKgF7QB/qBQ7KvvPFbQBYMkewt7/tW
sA3kwHbwQ7AT7AIFMALQDtLVviEFSoBHsGBKPZ+1pE1a2dhq/KiySW+yySiblBr/Qtn0Khtb5b2q
7B1ln1R1kMqxfZB2qDH3bY8blqxhi7LJqzG36cNq88TPVIZMIftoVtSXpiKkgU6OKzkJyW3GRM0a
/UjIBB0g3u8MHRZ19NKC6INO+4XsoQlRs4yfQQU/FjJJS6JOqe+F5x4hLTomajbpkKi3n6aFNGhO
1GzTDMl3QNvU42GSD5/b8lkT/7CHlsy54WTEKeiB1gA7oZ+Ewa6bg9oCang4ldJGjRxaf1X0P0cP
0lXHFpkO6jnjII1ksxRMpGnCzBgj2SGMB2nEHN3Ra1SwwFWnD3EzRiHRi7X6ETFnlSjIO8Qok+Cy
hNnAGRBWAV6BacoZR/9L1IyRM6doZEjOHU1kqD0HO+wlohv78GzRhJbBeC9WSqLPfM6kiiHzQe7m
5nxGu/I5gVmej8kl8llCXy0KHH6aM3qFZAyd12TKGCblErtFjPPCx0EN3TVN0KxuoMuBo3NPajpD
ooNNh583W5/Rr2GcFSvshCXPNHAMbotcTC4TBUuuZlEumRCrtShjcfkwrHKWJnSeyoBnkkvonay6
KlKxkVsvqrONGWOGhg2DcuaRje4uJbo6r7e7Bz99c+UPdVV+S6xrdOl2w4Ovzz35+iM0eqtPvWu9
4jzuSqE5Nt6xFw5f/nz7Dm3Y+cu//d9qw/0+OKxl+7WJ/ldf9bU9zg71jcmoc55Rz2l8rdrnXs5n
xTP/fun5UdL2UWJffuxInqzDfuDHRyi1GAYe8+bypJ0krUx6uUxGuXyS/1emVPmnQcP1m/O0u+wG
XjP0vWKltsbiMIxXi4vt0THPbcQMViP/y+o4a/lV9n9CnXIDd4WH2rZhVQ2DmAVxcYnL9XietmxM
hVGxHIYNbp8re26t5V8pukEQxm7sh0Hx/Goz/GU0T0Ply27LLfph8WzTD+JzcZO59XkakOqaG6wU
l2pu1LEUqhPrVdbgceZpcJP6TOUyq8bdOkT0gxWe9Ld1i2t+zeP5dZlfi2JW5zl3dE22XEPc4ikW
r4bePGXl3Frs14on0Vw3DhGlf5P2HEMWablB41xN2gXSL5RJe4z0x8o0ePG79W25+D2VdCnbpaRc
uakLlFPdHncbjfFj1dhv+fE1tJa5HlnQscCjno2tJKNSX6CBalgfb/tFq6xWo2wVHjE761avYIfV
ZpLDrq65tejkShA22ZIbMUouh83Tbp2RvcJidbLU2GuyKCIHY3lq5YmKqAca2TdKYii8uZXs88ZS
G5pzrMkdKbnqRqf5VB9/GU65flDzA4Z3YRt/9t2a/yvW1p4KvbUa1rL8oBVeYZTy1aaQWYcJmQEP
ZIRrMQ00mqzhNoWrPJ6UbPCDVwvIbrJ62GI8f0p3xqNkRyI17kOpOJTbQImWi8ZSUogzy3Rbu3Hj
+MzjhQq6iL4X5goeWy/sL6DdDb8mTv1YPfSYmKisrWAKNY5VV1n1SrRWjwpzy+g221+o+8GY2/AL
c5P7C9GqOzYJj2W3yrzl6clKxZuaqZQOHvAm2SybmK2Wlg9NeYeqpapbmp3xSgjaYs0Ia8FpZnxq
fGrMY63CddKT2uKwttUWH5+nbpq3klrPy0lq/80l+gxTf7c7z235jd25u2zWt++8/FvWvvca1Ln7
mtS5/yaocwe2qHMP1vLSn9+FDTXmf/c1R9rxu5mel2vxu7KZ7+RKaszvDYYjfXn+ltKLD60jx/yO
/h9QSwcImvnxSn4GAADcCwAAUEsBAhQAFAAICAgAAAAhAJr58Up+BgAA3AsAAAsACQAAAAAAAAAA
AAAAAAAAAGNsYXNzZXMuZGV4VVQFAAEAAAAAUEsFBgAAAAABAAEAQgAAAMAGAAAAAA==
###BOND_JAR_END###

###SOURCE_Unpair.java###
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.os.Looper;
import java.lang.reflect.Method;

public class Unpair {
    public static void main(String[] args) throws Exception {
        String targetMac = args.length > 0 ? args[0] : "";
        Looper.prepareMainLooper();
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        try {
            atClass.getMethod("initializeMainlineModules").invoke(null);
        } catch (Throwable t) {
            System.out.println("initMainline: " + t);
        }
        Object at = atClass.getMethod("systemMain").invoke(null);
        Context sysCtx = (Context) atClass.getMethod("getSystemContext").invoke(at);
        Context ctx = sysCtx.createPackageContext("com.android.shell", 0);
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        System.out.println("bm=" + bm);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        System.out.println("adapter=" + adapter);
        if (adapter == null) return;
        for (BluetoothDevice dev : adapter.getBondedDevices()) {
            System.out.println("Bonded: " + dev.getAddress() + " (" + dev.getName() + ")");
            if (targetMac.equalsIgnoreCase(dev.getAddress())) {
                Method m = BluetoothDevice.class.getMethod("removeBond");
                Object res = m.invoke(dev);
                System.out.println("removeBond(" + targetMac + ") -> " + res);
            }
        }
    }
}
