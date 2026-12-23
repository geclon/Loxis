#Requires -Version 7.4

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false

function Invoke-SharedBlock([ValidateSet('CONNECT','RELEASE','WATCHINFO')][string]$Name) {
    $env:LOXIS_SETUP_BLOCK = $Name
    $engine = Join-Path $PSHOME $(if ($IsWindows) { 'pwsh.exe' } else { 'pwsh' })
    $code = '
        $ErrorActionPreference = "Stop"
        $source = [IO.File]::ReadAllText($env:selfBat)
        $section = $env:LOXIS_SETUP_BLOCK
        $block = [regex]::Match($source, "(?ms)^###PS_${section}_BEGIN###\r?\n(.*?)\r?\n###PS_${section}_END###\r?$")
        if (!$block.Success) { throw "Missing setup program section: $section" }
        & ([scriptblock]::Create($block.Groups[1].Value))
    '
    # Inherit the terminal so ADB and PowerShell prompts are visible before Enter.
    $start = [Diagnostics.ProcessStartInfo]::new($engine)
    $start.UseShellExecute = $false
    foreach ($argument in @('-NoLogo','-NoProfile','-Command',$code)) { $start.ArgumentList.Add($argument) }
    $child = [Diagnostics.Process]::Start($start)
    try {
        $child.WaitForExit()
        if ($child.ExitCode -ne 0) { throw "Watch setup did not complete ($Name)." }
    } finally {
        $child.Dispose()
    }
}

function Get-SetupAdb {
    foreach ($sdk in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)) {
        if (!$sdk) { continue }
        $candidate = Join-Path $sdk 'platform-tools/adb'
        if (Test-Path -LiteralPath $candidate -PathType Leaf) { return $candidate }
    }
    $command = Get-Command adb -CommandType Application -ErrorAction Ignore | Select-Object -First 1
    if ($command) { return $command.Source }
    $bundled = Join-Path $PSScriptRoot 'platform-tools/adb'
    if (Test-Path -LiteralPath $bundled -PathType Leaf) { return $bundled }

    if ($IsMacOS) {
        $platform = 'darwin'
        $cache = Join-Path $HOME 'Library/Caches/Loxis'
    } elseif ($IsLinux -and [Runtime.InteropServices.RuntimeInformation]::OSArchitecture -eq 'X64') {
        $platform = 'linux'
        $cache = if ($env:XDG_CACHE_HOME) { Join-Path $env:XDG_CACHE_HOME 'loxis' } else { Join-Path $HOME '.cache/loxis' }
    } else {
        throw 'Install Android Platform Tools for your system and put adb on PATH.'
    }
    $destination = Join-Path $cache ("platform-tools-" + $platform)
    $adb = Join-Path $destination 'adb'
    if (Test-Path -LiteralPath $adb -PathType Leaf) { return $adb }

    Write-Host 'Downloading Android Platform Tools from Google.'
    $workspace = Join-Path $cache ('download-' + [Guid]::NewGuid().ToString('N'))
    $null = [IO.Directory]::CreateDirectory($workspace)
    try {
        $archive = Join-Path $workspace 'platform-tools.zip'
        Invoke-WebRequest -Uri "https://dl.google.com/android/repository/platform-tools-latest-$platform.zip" -OutFile $archive -TimeoutSec 90
        [IO.Compression.ZipFile]::ExtractToDirectory($archive, (Join-Path $workspace 'unpacked'))
        $extracted = Join-Path $workspace 'unpacked/platform-tools'
        $extractedAdb = Join-Path $extracted 'adb'
        [IO.File]::SetUnixFileMode($extractedAdb, 'UserRead, UserWrite, UserExecute')
        try { [IO.Directory]::Move($extracted, $destination) }
        catch [IO.IOException] {
            if (!(Test-Path -LiteralPath $adb -PathType Leaf)) { throw }
        }
    } finally {
        [IO.Directory]::Delete($workspace, $true)
    }
    return $adb
}

function Get-SetupApk([bool]$SkipUpdate) {
    if (!$SkipUpdate -and $env:LOXIS_SKIP_UPDATE_CHECK -ne '1') {
        Invoke-SharedBlock RELEASE
    }
    foreach ($relative in @('Loxis-WearOS.apk', '../Loxis-WearOS.apk', '../wear-app/app/build/outputs/apk/debug/app-debug.apk')) {
        $candidate = Join-Path $PSScriptRoot $relative
        if (Test-Path -LiteralPath $candidate -PathType Leaf) {
            return (Resolve-Path -LiteralPath $candidate).ProviderPath
        }
    }
    throw 'Loxis-WearOS.apk is missing. Put it beside setup-watch.sh or allow the release download.'
}

function Connect-SetupWatch([string]$Address) {
    while (!$Address) {
        $env:probeMode = 'discover'
        if ([IO.File]::Exists($env:discoverFile)) { [IO.File]::Delete($env:discoverFile) }
        Invoke-SharedBlock CONNECT
        if (![IO.File]::Exists($env:discoverFile)) { throw 'Watch selection cancelled.' }
        $choice = [IO.File]::ReadAllText($env:discoverFile).Trim()
        if ($choice -match '^PAIR=(.+)$' -and !$env:checkOnly) {
            $env:pairAddr = $Matches[1]
            & $env:adbPath pair $env:pairAddr
            if ($LASTEXITCODE -ne 0) { Write-Warning 'Pairing failed. Select P to try with a fresh code.' }
            else { Write-Host 'Close the pairing dialog on the watch. Select the address from the main Wireless debugging screen.' }
        } elseif ($choice -match '^CONNECT=(.+)$') {
            $Address = $Matches[1]
        } else {
            throw 'Invalid watch selection.'
        }
    }
    $env:watchAddr = $Address
    $env:probeMode = 'connect'
    Invoke-SharedBlock CONNECT
    if (![IO.File]::Exists($env:connectFile) -or [IO.File]::ReadAllText($env:connectFile).Trim() -notmatch '^TARGET=(.+)$') {
        throw 'ADB did not verify a watch.'
    }
    $env:watchSerial = $Matches[1]
}

function Invoke-SelectedAdb([string[]]$Arguments, [switch]$Optional) {
    if (!$env:watchSerial) { throw 'ADB has no verified watch.' }
    $result = & $env:adbPath -s $env:watchSerial @Arguments 2>&1
    if ($LASTEXITCODE -eq 0) { return $result }
    $message = "ADB failed: $($Arguments -join ' ')"
    if ($Optional) { Write-Warning $message; return }
    $result | Out-Host
    throw $message
}

function Get-SetupWatchSerial {
    $serial = ((Invoke-SelectedAdb @('shell','getprop','ro.serialno')) -join '').Trim()
    if ($serial -notmatch '^[a-zA-Z0-9._-]+$' -or $serial -in @('unknown','null') -or $serial -match '^0+$') {
        throw 'Could not verify the watch hardware serial. Reconnect before installing.'
    }
    return $serial
}

function Enable-SetupPermissions([bool]$Full) {
    $app = 'com.loxis.wear'
    $null = Invoke-SelectedAdb @('shell','pm','grant',$app,'android.permission.WRITE_SECURE_SETTINGS')
    Write-Host 'Battery optimization left unchanged. Review Loxis in watch battery settings if needed.'
    $permissions = @('BLUETOOTH_CONNECT', 'BLUETOOTH_SCAN', 'POST_NOTIFICATIONS')
    if ($Full) {
        $permissions += @('READ_CONTACTS','WRITE_CONTACTS','READ_CALL_LOG','WRITE_CALL_LOG','READ_MEDIA_IMAGES','READ_MEDIA_VIDEO','READ_MEDIA_AUDIO')
        $null = Invoke-SelectedAdb @('shell','appops','set',$app,'MANAGE_EXTERNAL_STORAGE','allow') -Optional
        $null = Invoke-SelectedAdb @('shell','cmd','notification','allow_listener',"$app/com.gw7.netbridge.ancs.TelegramNotificationListenerService") -Optional
        $null = Invoke-SelectedAdb @('shell','cmd','notification','allow_dnd',$app) -Optional
        $service = "$app/com.gw7.netbridge.media.BezelAndOutputBridgeService"
        $current = Invoke-SelectedAdb @('shell','settings','get','secure','enabled_accessibility_services') -Optional
        $value = ($current -join '').Trim()
        if ($null -ne $current -and ($value -eq 'null' -or $value -match '^(?:[\w.]+/[\w.$]+(?::[\w.]+/[\w.$]+)*)?$')) {
            $services = @($value -split ':' | Where-Object { $_ -and $_ -ne 'null' })
            if ($service -notin $services) {
                $null = Invoke-SelectedAdb @('shell','settings','put','secure','enabled_accessibility_services',(($services + $service) -join ':')) -Optional
            }
            $null = Invoke-SelectedAdb @('shell','settings','put','secure','accessibility_enabled','1') -Optional
        }
    }
    foreach ($permission in $permissions) {
        $null = Invoke-SelectedAdb @('shell','pm','grant',$app,"android.permission.$permission") -Optional
    }
    $null = Invoke-SelectedAdb @('shell','appops','set',$app,'POST_NOTIFICATION','allow') -Optional
}

function Enable-SetupNotificationDelegate {
    $location = (Invoke-SelectedAdb @('shell','pm','path','com.loxis.wear') -Optional) -join "`n"
    if ($location -match '(?m)^package:(/[\w./=+@~-]+/base\.apk)\s*$') {
        $null = Invoke-SelectedAdb @('shell',"CLASSPATH=$($Matches[1]) app_process /system/bin com.gw7.netbridge.ShellDelegateInit") -Optional
    } else {
        Write-Warning 'Could not locate Loxis for shell notification delegation.'
    }
}

function Invoke-WatchSetup([string[]]$SetupArguments) {
    if ($SetupArguments -contains '--help' -or $SetupArguments -contains '-h') {
        Write-Host 'Usage: bash setup-watch.sh [IPv4:port] [--check | --repair] [--skip-update-check]'
        Write-Host 'Check verifies the watch connection only. Repair checks the companion and SysProxy without installing the APK.'
        return
    }
    $check = $SetupArguments -contains '--check'
    $repair = $SetupArguments -contains '--repair'
    $positionals = @($SetupArguments | Where-Object { $_ -notin @('--check','--repair','--skip-update-check') })
    if (($check -and $repair) -or $positionals.Count -gt 1 -or
        ($positionals.Count -eq 1 -and $positionals[0] -notmatch '^([0-9]{1,3}\.){3}[0-9]{1,3}:[0-9]{1,5}$')) {
        throw 'Use one watch IPv4:port and at most one of --check or --repair. Run --help for usage.'
    }

    $env:selfBat = Join-Path $PSScriptRoot 'setup-watch.bat'
    if (!(Test-Path -LiteralPath $env:selfBat -PathType Leaf)) { throw 'Keep setup-watch.bat beside setup-watch.sh.' }
    $env:toolsDir = $PSScriptRoot
    $env:LOXIS_SETUP_FRONTEND = 'unix'
    $env:LOXIS_EXPECTED_WATCH_SERIAL = ''
    $env:checkOnly = if ($check) { '1' } else { '' }
    $env:pairAddr = ''
    $env:watchSerial = ''
    $env:adbPath = Get-SetupAdb
    $workspace = [IO.Directory]::CreateTempSubdirectory('loxis-setup-')
    try {
        $env:releaseMeta = Join-Path $workspace.FullName 'release'
        $env:discoverFile = Join-Path $workspace.FullName 'discovery'
        $env:connectFile = Join-Path $workspace.FullName 'connection'
        $env:watchInfoFile = Join-Path $workspace.FullName 'watch'
        Connect-SetupWatch $positionals[0]
        if ($check) { Write-Host 'Verified watch connection.'; return }
        if ($repair) {
            if ((Read-Host 'Repair SysProxy and check pairings? [y/N]') -notmatch '^(y|yes)$') { throw 'Setup cancelled.' }
            $env:probeMode = 'repair'
            Invoke-SharedBlock CONNECT
            return
        }

        Invoke-SharedBlock WATCHINFO
        $watchInfo = if ([IO.File]::Exists($env:watchInfoFile)) { Get-Content -Raw -LiteralPath $env:watchInfoFile }
        $installed = $watchInfo -match '(?m)^INSTALLED_VER=(\S+)\r?$'
        if ($installed) { Write-Host "On watch: Loxis $($Matches[1])" }
        $env:LOXIS_EXPECTED_WATCH_SERIAL = Get-SetupWatchSerial
        if ($installed) { Write-Host '[U] Update the existing Loxis APK' }
        Write-Host '[B] Basic setup  [F] Full setup with additional permissions  [R] Repair  [C] Cancel'
        do {
            $mode = Read-Host 'Choose a setup mode'
            if ($mode -in @('C','')) { throw 'Setup cancelled.' }
        } until ($mode -in @('B','F','R') -or ($installed -and $mode -eq 'U'))
        if ($mode -eq 'R') {
            if ((Read-Host 'Repair SysProxy and check pairings? [y/N]') -notmatch '^(y|yes)$') { throw 'Setup cancelled.' }
            $env:probeMode = 'repair'
            Invoke-SharedBlock CONNECT
            return
        }

        $apk = Get-SetupApk ($SetupArguments -contains '--skip-update-check')
        if (!$installed) {
            Write-Host 'Checking the Android companion and SysProxy before the first installation.'
            $env:probeMode = 'prepare'
            try { Invoke-SharedBlock CONNECT }
            catch { throw 'Preparation incomplete. Follow the message above and rerun setup-watch.sh to install the APK.' }
        }
        if ((Get-SetupWatchSerial) -cne $env:LOXIS_EXPECTED_WATCH_SERIAL) { throw 'The ADB target changed before installation.' }
        Invoke-SelectedAdb @('install','-r','-t',$apk) | Out-Host
        if ($mode -ne 'U') { Enable-SetupPermissions ($mode -eq 'F') }
        if ($mode -eq 'F' -or ($mode -eq 'U' -and $watchInfo -match '(?m)^FULL_ALREADY=1\s*$')) {
            Enable-SetupNotificationDelegate
        }
        $env:probeMode = 'repair'
        Invoke-SharedBlock CONNECT
        Write-Host 'Loxis installation and watch setup finished.'
        if ($mode -eq 'U' -and [IO.File]::Exists($env:releaseMeta)) {
            if ([IO.File]::ReadAllText($env:releaseMeta) -match '(?m)^ipaStatus=changed\r?$') {
                Write-Host 'This release also includes a newer iPhone IPA. Update it through SideStore.'
            }
        }
    } finally {
        $workspace.Delete($true)
    }
}

try { Invoke-WatchSetup -SetupArguments $args }
catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
}
