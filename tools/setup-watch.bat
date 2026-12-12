@echo off
setlocal EnableExtensions DisableDelayedExpansion
set "toolsDir=%~dp0"
set "watchAddr="
set "noPause="
:args
if "%~1"=="" goto setup
if /i "%~1"=="--help" goto help
if /i "%~1"=="-h" goto help
if "%~1"=="/?" goto help
if /i "%~1"=="--nopause" (
    set "noPause=1"
) else (
    if defined watchAddr goto invalidArgs
    set "watchAddr=%~1"
)
shift
goto args

:setup
set "adbPath=%toolsDir%platform-tools\adb.exe"
if exist "%adbPath%" goto checkTools
for %%A in (adb.exe) do set "adbPath=%%~$PATH:A"
if defined adbPath goto checkTools
set "adbPath=%toolsDir%platform-tools\adb.exe"
echo Downloading Android platform tools from Google to this folder...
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
"%adbPath%" version >nul 2>&1 && goto apk

:toolsFailed
echo Could not prepare ADB. Check your internet connection and try again.
echo If needed, download Platform Tools for Windows from Google:
echo https://developer.android.com/tools/releases/platform-tools
echo Extract the platform-tools folder beside setup-watch.bat, then press R.
choice /c RC /n /m "[R]etry or [C]ancel: "
if errorlevel 2 goto cancelled
if errorlevel 1 goto setup
goto cancelled

:apk
set "apkPath=%toolsDir%Loxis-WearOS.apk"
if not exist "%apkPath%" set "apkPath=%toolsDir%..\Loxis-WearOS.apk"
if not exist "%apkPath%" set "apkPath=%toolsDir%..\wear-app\app\build\outputs\apk\debug\app-debug.apk"
if not exist "%apkPath%" (
    echo Place Loxis-WearOS.apk beside setup-watch.bat and run setup again.
    goto failed
)
echo.
echo Basic setup installs Loxis, changes secure settings for the bridge,
echo grants Bluetooth and notification permissions and allows background use.
echo Full setup also requests all files, media, contacts, call history,
echo notification access, Accessibility and Do Not Disturb control.
echo This will not revoke permissions from a previous installation.
choice /c BFC /n /m "Choose [B]asic, [F]ull or [C]ancel: "
if errorlevel 3 exit /b 1
if not errorlevel 1 exit /b 1
set "fullSetup="
if errorlevel 2 set "fullSetup=1"
setlocal EnableDelayedExpansion
set "pairAddr="
echo.
echo Keep the watch awake. Connect it and this PC to the same Wi-Fi.
echo Watch: Settings ^> Developer options ^> Wireless debugging.
echo Use the numbers on YOUR watch. The examples below are made up.
if defined watchAddr goto checkConnection

:pair
echo.
echo STEP 1 - Has this PC already been paired with your watch?
echo   YES: Press Enter to skip pairing and go to Step 2.
echo   NO:  Tap Pair new device on the watch. Keep that screen open.
echo        Find IP address ^& port. Example: 192.0.2.20:37123
echo        You will enter the six-digit code separately.
set "pairAddr="
set /p "pairAddr=Pairing IP:port [Enter = already paired, Q = cancel]: "
if not defined pairAddr goto address
if /i "!pairAddr!"=="Q" goto cancelled
set "endpoint=!pairAddr!"
call :validateAddress
if errorlevel 1 goto pair

:code
echo.
echo On the SAME screen, find the six-digit Wi-Fi pairing code.
echo Example: 042681. The number after the colon is the port.
set "pairCode="
set /p "pairCode=Pairing code [6 digits, Enter = new pairing address, Q = cancel]: "
if not defined pairCode goto pair
if /i "!pairCode!"=="Q" goto cancelled
rem Read input as data. Do not put the pairing code on the process command line.
powershell.exe -NoProfile -Command ^
    "$code = $env:pairCode; $env:pairCode = $null;" ^
    "if ($code -notmatch '^[0-9]{6}$') { exit 2 };" ^
    "$reply = $code | & $env:adbPath pair $env:pairAddr;" ^
    "if ($LASTEXITCODE -ne 0 -or -not ($reply -match 'Successfully paired')) { exit 1 }"
set "pairCode="
if errorlevel 3 goto pairFailed
if errorlevel 2 (
    echo Enter exactly six digits, including any zero at the start.
    echo If you entered a port, look for Wi-Fi pairing code instead.
    goto code
)
if errorlevel 1 goto pairFailed
echo Paired successfully. You can now leave the pairing screen.
goto address

:pairFailed
echo.
echo Pairing failed. The code may have expired.
echo Close Pair new device, open it again and use the NEW address and code.
echo If your PC is already listed under Paired devices, press Enter below.
goto pair

:address
echo.
echo STEP 2 - Connect to your watch
echo Return to the main Wireless debugging screen. Close Pair new device.
echo Find IP address ^& port. The port is different from the pairing port.
echo Example: 192.0.2.20:40891  ^(type the full address, including the colon^).
set "watchAddr="
set /p "watchAddr=Connection IP:port [P = pair again, Q = cancel]: "
if not defined watchAddr goto connectFailed
if /i "!watchAddr!"=="P" goto pair
if /i "!watchAddr!"=="Q" goto cancelled

:checkConnection
set "endpoint=!watchAddr!"
call :validateAddress
if errorlevel 1 goto address
if "!watchAddr!"=="!pairAddr!" (
    echo That was the pairing address. Go back one screen on the watch.
    goto address
)
echo Connecting... Approve the request on the watch if asked.
"!adbPath!" connect "!watchAddr!" || goto connectFailed
rem Some adb versions exit successfully even when connect reports a refusal.
powershell.exe -NoProfile -Command "$state = & $env:adbPath -s $env:watchAddr get-state; if ($LASTEXITCODE -ne 0 -or $state -ne 'device') { exit 1 }" || goto connectFailed
echo.
echo STEP 3 - Installing Loxis. Keep the watch awake.
"!adbPath!" -s "!watchAddr!" install -r -t "!apkPath!" || goto installFailed
echo Granting WRITE_SECURE_SETTINGS...
"!adbPath!" -s "!watchAddr!" shell pm grant com.loxis.wear android.permission.WRITE_SECURE_SETTINGS || goto grantFailed
if not defined fullSetup goto background
echo Granting external storage access...
"!adbPath!" -s "!watchAddr!" shell appops set com.loxis.wear MANAGE_EXTERNAL_STORAGE allow || echo Warning: could not grant MANAGE_EXTERNAL_STORAGE via appops.
:background
echo Adding Loxis to the device idle whitelist...
"!adbPath!" -s "!watchAddr!" shell dumpsys deviceidle whitelist +com.loxis.wear || echo Warning: could not add com.loxis.wear to deviceidle whitelist.
if not defined fullSetup goto permissions
echo Enabling the notification listener...
"!adbPath!" -s "!watchAddr!" shell cmd notification allow_listener com.loxis.wear/com.gw7.netbridge.ancs.TelegramNotificationListenerService || echo Warning: could not enable NotificationListenerService.
echo Granting Do Not Disturb access...
"!adbPath!" -s "!watchAddr!" shell cmd notification allow_dnd com.loxis.wear || echo Warning: could not grant Do Not Disturb access.

echo Enabling the Loxis accessibility service...
set "a11yService=com.loxis.wear/com.gw7.netbridge.media.BezelAndOutputBridgeService"
set "curA11y="
set "newA11y="
set "a11yRead="
rem Check that adb succeeded before treating empty output as an empty service list.
for /f "usebackq delims=" %%S in (`""!adbPath!" -s "!watchAddr!" shell settings get secure enabled_accessibility_services ^&^& echo A11Y_READ_OK"`) do (
    if "%%S"=="A11Y_READ_OK" (set "a11yRead=1") else set "curA11y=%%S"
)
if defined a11yRead (
    if not defined curA11y (
        set "newA11y=!a11yService!"
    ) else if /i "!curA11y!"=="null" (
        set "newA11y=!a11yService!"
    ) else (
        rem Include both separators so a similar component name does not count as a match.
        set "checkA11y=:!curA11y!:"
        if "!checkA11y::com.loxis.wear/com.gw7.netbridge.media.BezelAndOutputBridgeService:=:!"=="!checkA11y!" set "newA11y=!curA11y!:!a11yService!"
    )
    if defined newA11y (
        "!adbPath!" -s "!watchAddr!" shell settings put secure enabled_accessibility_services "!newA11y!" || echo Warning: could not register the Loxis accessibility service.
    )
    "!adbPath!" -s "!watchAddr!" shell settings put secure accessibility_enabled 1 || echo Warning: could not enable accessibility.
) else (
    echo Warning: could not read enabled accessibility services. Skipping accessibility setup.
)

:permissions
set "extraPermissions="
if defined fullSetup set "extraPermissions=android.permission.READ_CONTACTS android.permission.WRITE_CONTACTS android.permission.READ_CALL_LOG android.permission.WRITE_CALL_LOG android.permission.READ_MEDIA_IMAGES android.permission.READ_MEDIA_VIDEO android.permission.READ_MEDIA_AUDIO"
echo Granting selected permissions...
for %%P in (
    android.permission.BLUETOOTH_CONNECT
    android.permission.BLUETOOTH_SCAN
    android.permission.POST_NOTIFICATIONS
    %extraPermissions%
) do (
    "!adbPath!" -s "!watchAddr!" shell pm grant com.loxis.wear %%P 2>nul || echo Warning: could not grant %%P
    if "%%P"=="android.permission.POST_NOTIFICATIONS" (
        "!adbPath!" -s "!watchAddr!" shell appops set com.loxis.wear POST_NOTIFICATION allow 2>nul || echo Warning: could not set POST_NOTIFICATION appop.
    )
)

if not defined fullSetup goto finished
echo Initializing shell notification delegation...
set "remoteApk="
for /f "usebackq tokens=1* delims=:" %%A in (`""!adbPath!" -s "!watchAddr!" shell pm path com.loxis.wear"`) do (
    if /i "%%A"=="package" if not defined remoteApk set "remoteApk=%%B"
)
if defined remoteApk (
    "!adbPath!" -s "!watchAddr!" shell "CLASSPATH=!remoteApk! app_process /system/bin com.gw7.netbridge.ShellDelegateInit" || echo Warning: ShellDelegateInit did not complete ^(local ANCS channel fallback remains active^).
) else (
    echo Warning: could not locate the installed APK for ShellDelegateInit ^(local ANCS channel fallback remains active^).
)

:finished
echo Loxis installation and watch setup finished. Open Loxis on the watch and allow any permissions it requests.
if not defined noPause pause
exit /b 0

:validateAddress
rem Validate both interactive and command-line addresses before calling adb.
powershell.exe -NoProfile -Command ^
    "$a = $env:endpoint;" ^
    "if ($a -match '^[0-9]+$') { Write-Host 'You entered only a number. Copy the full IP address AND port, including the colon.'; exit 1 };" ^
    "if ($a -notmatch '^((?:[0-9]{1,3}\.){3}[0-9]{1,3}):([0-9]{1,5})$') { Write-Host 'Use four numbers separated by dots, then a colon and the port.'; exit 1 };" ^
    "$ip = $Matches[1]; $port = [int]$Matches[2];" ^
    "foreach ($part in $ip.Split('.')) { if ([int]$part -gt 255 -or $part -match '^0[0-9]') { Write-Host 'Check the IP address on your watch.'; exit 1 } };" ^
    "if ($ip -match '^(0|127)\.' -or [int]$ip.Split('.')[0] -ge 224) { Write-Host 'Use the Wi-Fi IP address of your watch.'; exit 1 };" ^
    "if ($port -lt 1 -or $port -gt 65535) { Write-Host 'Check the port after the colon.'; exit 1 }; exit 0"
exit /b %errorlevel%

:connectFailed
echo.
echo Could not connect. Wake the watch and check that both devices use the same Wi-Fi.
echo Read IP address ^& port again. It can change when Wi-Fi reconnects.
echo If you already paired, just retry Step 2. Otherwise type P.
goto address

:installFailed
echo.
echo Android could not install Loxis. Read the error above.
echo For INSTALL_FAILED_UPDATE_INCOMPATIBLE, the old app uses another signing key.
echo Back up your data before removing it. Setup never uninstalls your apps.
goto retryInstall

:grantFailed
echo.
echo Loxis is installed, but the required system permission was not granted.
echo Check the watch for a permission request and keep debugging enabled.

:retryInstall
choice /c RAC /n /m "[R]etry on this address, [A]nother address or [C]ancel: "
if errorlevel 3 goto cancelled
if errorlevel 2 goto address
if errorlevel 1 goto checkConnection

:cancelled
echo Setup cancelled.
exit /b 1

:invalidArgs
echo Expected one watch connection address. See --help.
:failed
echo Loxis setup did not complete.
if not defined noPause pause
exit /b 1

:help
echo Usage: setup-watch.bat [IP:port] [--nopause]
echo Place Loxis-WearOS.apk beside this script. Omit the address for first-time pairing.
echo For an already paired watch, use the IP:port from the Wireless debugging screen.
echo Press P at the connection prompt to pair again. Use Q to cancel.
echo --nopause skips the final pause. Setup always asks you to choose Basic, Full or Cancel.
exit /b 0
