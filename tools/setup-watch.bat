@echo off
setlocal EnableExtensions DisableDelayedExpansion
set "adbPath=%~dp0platform-tools\adb.exe"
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
if exist "%adbPath%" goto apk
for %%A in (adb.exe) do set "adbPath=%%~$PATH:A"
if defined adbPath goto apk
if exist "%toolsDir%install-tools.bat" call "%toolsDir%install-tools.bat" --nopause
set "adbPath=%toolsDir%platform-tools\adb.exe"
if not exist "%adbPath%" (
    echo Could not find Android platform-tools after setup.
    goto failed
)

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
if defined watchAddr goto connect
echo Enable Wireless debugging on the watch and connect the PC to the same Wi-Fi.
set "pairAddr="
set /p "pairAddr=Pair new device IP:port (press Enter if already paired): "
if not defined pairAddr goto address
setlocal EnableDelayedExpansion
"!adbPath!" pair "!pairAddr!" || goto failed
endlocal
:address
set /p "watchAddr=Connection IP:port from the main Wireless debugging screen: "
if not defined watchAddr goto failed

:connect
setlocal EnableDelayedExpansion
"!adbPath!" connect "!watchAddr!" || goto failed
"!adbPath!" -s "!watchAddr!" get-state || goto failed
"!adbPath!" -s "!watchAddr!" install -r -t "!apkPath!" || goto failed
echo Granting WRITE_SECURE_SETTINGS...
"!adbPath!" -s "!watchAddr!" shell pm grant com.loxis.wear android.permission.WRITE_SECURE_SETTINGS || goto failed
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
echo --nopause skips the final pause. Setup always asks you to choose Basic, Full or Cancel.
exit /b 0
