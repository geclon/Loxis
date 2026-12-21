#requires -Version 7.4
# Run with pwsh -NoProfile -File tools/test-setup-watch-unix.ps1. No watch, APK or network needed.
$ErrorActionPreference = 'Stop'

function Assert-True($Condition, $Message) {
    if (!$Condition) { throw "$Message`n$($events -join "`n")" }
}

function Test-Wrapper {
    $bash = (Get-Command bash -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1).Source
    if ($IsWindows -and (Test-Path "$env:ProgramFiles\Git\bin\bash.exe")) {
        $bash = "$env:ProgramFiles\Git\bin\bash.exe"
    }
    if (!$bash) { Write-Warning 'Bash unavailable. Skipping wrapper test.'; return }
    # A dummy sibling records arguments and exits with a distinctive failure code.
    Copy-Item (Join-Path $PSScriptRoot 'setup-watch.sh') $fixture
    Set-Content (Join-Path $fixture 'setup-watch-unix.ps1') 'Write-Output ($args -join "|"); exit 23'
    $PSNativeCommandUseErrorActionPreference = $false
    $output = & $bash (Join-Path $fixture 'setup-watch.sh') '192.0.2.1:5555' --check --skip-update-check 'one argument'
    Assert-True ($LASTEXITCODE -eq 23 -and $output -ceq '192.0.2.1:5555|--check|--skip-update-check|one argument') "Wrapper lost arguments or exit status ($output)"
}

function Test-SharedBondParser {
    # Exercise the Unix child process with the actual parser but no ADB commands.
    $bat = Get-Content (Join-Path $PSScriptRoot 'setup-watch.bat') -Raw -Encoding UTF8
    $block = [regex]::Match($bat, '(?ms)^###PS_CONNECT_BEGIN###\r?\n(.*?)\r?\n###PS_CONNECT_END###').Groups[1].Value
    $functions = [scriptblock]::Create($block).Ast.EndBlock.Statements |
        Where-Object { $_ -is [Management.Automation.Language.FunctionDefinitionAst] }
    $tests = {
        $wear = 'Companion address=00:11:22:33:05:06 Companion type=BLE Companion OS type=Android'
        $bt16 = @"
State: ON
Bonded devices:
  XX:XX:XX:XX:05:06 [ DUAL ][ 0x5a020c ] Tablet
  XX:XX:XX:XX:03:04 [ DUAL ][ 0x7a020c ] Phone
"@
        $state = Parse-WatchCompanionState $wear $bt16
        if (!$state.HasIphone -or !$state.CompanionEntry.IsPhone -or $state.CompanionEntry.IsDisconnected) {
            throw 'Android 16 bracketed class or missing connection evidence misread'
        }
        $bt17 = @"
State: ON
Bonded devices: 3
  XX:XX:XX:XX:01:02 [ DUAL ] [0x244404] Audio
  XX:XX:XX:XX:03:04 [ DUAL ] [0x5A020C] Phone
    [BR/EDR UUIDs]: 0000110a-0000-1000-8000-00805f9b34fb
    [LE UUIDs]: 7905f431-b5ce-4e99-a40f-4b1e122d00d0
  XX:XX:XX:XX:05:06 (Public ) => XX:XX:XX:XX:15:16 [ DUAL ] [0x5A020C] Tablet [ACL BR/EDR:N LE:N]
    [BR/EDR UUIDs]:
    [LE UUIDs]:
"@
        $state = Parse-WatchCompanionState $wear $bt17
        if (!$state.BondsComplete -or $state.IphoneEntries.Count -ne 1 -or !$state.BondedDevices[1].IsIphone -or
            !$state.CompanionEntry.IsPhone -or !$state.CompanionEntry.IsDisconnected -or $state.CompanionEntry.IsIphone) {
            throw 'Android 17 class, alias or UUID ownership misread'
        }
    }
    $env:selfBat = Join-Path $fixture 'setup-watch.bat'
    Set-Content $env:selfBat @('###PS_CONNECT_BEGIN###'; $functions.Extent.Text; $tests.ToString(); '###PS_CONNECT_END###')
    Invoke-SharedBlock CONNECT
}

function Test-SharedConnection {
    if ($IsWindows) { return }
    $sdk = Join-Path $fixture 'mock Android SDK'
    $platformTools = Join-Path $sdk 'platform-tools'
    $null = [IO.Directory]::CreateDirectory($platformTools)
    $fakeAdb = Join-Path $platformTools 'adb'
    $program = @'
#!/bin/sh
printf '%s\n' "$*" >> "$LOXIS_ADB_TEST_LOG"
case "$*" in
    devices) printf 'List of devices attached\n192.0.2.1:5555\tdevice\n' ;;
    'mdns services') exit 0 ;;
    '-s 192.0.2.1:5555 shell pm list features') printf 'feature:android.hardware.type.watch\n' ;;
    *) exit 9 ;;
esac
'@
    [IO.File]::WriteAllText($fakeAdb, ($program -replace '\r\n', "`n") + "`n")
    [IO.File]::SetUnixFileMode($fakeAdb, 'UserRead, UserWrite, UserExecute')
    $savedSdk = $env:ANDROID_HOME
    try {
        $env:ANDROID_HOME = $sdk
        $env:LOXIS_ADB_TEST_LOG = Join-Path $fixture 'adb.log'
        & bash (Join-Path $PSScriptRoot 'setup-watch.sh') '192.0.2.1:5555' --check
        Assert-True ($LASTEXITCODE -eq 0) 'Real wrapper and shared PowerShell could not verify the mocked watch'
        $commands = @(Get-Content -LiteralPath $env:LOXIS_ADB_TEST_LOG)
        Assert-True ($commands.Count -eq 5 -and $commands[-1] -eq '-s 192.0.2.1:5555 shell pm list features') 'Check touched the watch outside the expected inspection'
    } finally {
        $env:ANDROID_HOME = $savedSdk
        $env:LOXIS_ADB_TEST_LOG = $null
    }
}

function Invoke-Scenario([string[]]$Options = @(), [string]$Answer, [switch]$Existing,
                         [switch]$FailPrepare, [switch]$ChangeTarget, [switch]$Discover) {
    $events.Clear()
    $answers = [Collections.Generic.Queue[string]]::new()
    if ($Answer) { $answers.Enqueue($Answer) }
    function Read-Host { $answers.Dequeue() }
    function Get-SetupAdb { Join-Path $fixture 'mock-adb' }
    function Invoke-SharedBlock([string]$Name) {
        switch ($Name) {
            CONNECT {
                $events.Add($env:probeMode)
                switch ($env:probeMode) {
                    discover { Set-Content -LiteralPath $env:discoverFile -Value 'CONNECT=192.0.2.1:5555' }
                    connect {
                        Assert-True ($env:watchAddr -ceq '192.0.2.1:5555') 'Incorrect endpoint'
                        Set-Content -LiteralPath $env:connectFile -Value 'TARGET=selected._adb-tls-connect._tcp'
                    }
                    prepare { if ($FailPrepare) { throw 'Mock preparation failed' } }
                    repair {}
                    default { throw "Unexpected probe $env:probeMode" }
                }
            }
            WATCHINFO {
                $events.Add('watchinfo')
                if ($Existing) { Set-Content $env:watchInfoFile "INSTALLED_VER=1.0`nINSTALLED_CODE=1`nFULL_ALREADY=0" }
            }
            default { throw "Unexpected shared block $Name" }
        }
    }
    function Invoke-SelectedAdb([string[]]$Arguments, [switch]$Optional) {
        Assert-True ($env:watchSerial -ceq 'selected._adb-tls-connect._tcp') 'Lost selected serial'
        $command = $Arguments -join ' '
        $events.Add($command)
        switch ($command) {
            'shell getprop ro.serialno' { if ($ChangeTarget -and 'prepare' -in $events) { 'TEST456' } else { 'TEST123' } }
            'shell settings get secure enabled_accessibility_services' { 'other/Service' }
            'shell pm path com.loxis.wear' { 'package:/data/app/test/base.apk' }
        }
    }
    try {
        if (!$Discover) { $Options += '192.0.2.1:5555' }
        Invoke-WatchSetup ($Options + '--skip-update-check') *> $null
    } catch {
        if ($Answer -eq 'N' -and $_.Exception.Message -eq 'Setup cancelled.') { return }
        if ($FailPrepare -and $_.Exception.Message -like 'Preparation incomplete.*') { return }
        if ($ChangeTarget -and $_.Exception.Message -like '*target changed*') { return }
        throw
    }
    Assert-True (!$FailPrepare -and !$ChangeTarget) 'Preparation failure was ignored'
    Assert-True (!$answers.Count) 'Expected a confirmation prompt'
}

$events = [Collections.Generic.List[string]]::new()
$fixture = [IO.Directory]::CreateTempSubdirectory('Loxis tests ').FullName
try {
    Test-Wrapper
    Test-SharedConnection
    # Load definitions only. Give them their own script root, away from real APKs.
    $source = Get-Content (Join-Path $PSScriptRoot 'setup-watch-unix.ps1') -Raw
    $definitions = [scriptblock]::Create($source).Ast.EndBlock.Statements |
        Where-Object { $_ -is [Management.Automation.Language.FunctionDefinitionAst] }
    $scriptPath = Join-Path $fixture 'definitions.ps1'
    Set-Content $scriptPath ($definitions | ForEach-Object { $_.Extent.Text })
    . $scriptPath
    Test-SharedBondParser
    Set-Content (Join-Path $fixture 'setup-watch.bat') 'mock'

    Invoke-Scenario --check
    Assert-True (($events -join ',') -eq 'connect') 'Check did more than verify connectivity'
    Invoke-Scenario --check -Discover
    Assert-True (($events -join ',') -eq 'discover,connect') 'Discovery missed the selected watch'
    Invoke-Scenario --repair N
    Assert-True (($events -join ',') -eq 'connect') 'Cancelled repair changed the watch'
    Invoke-Scenario --repair Y
    Assert-True (($events -join ',') -eq 'connect,repair') 'Repair must work without an APK'

    Set-Content (Join-Path $fixture 'Loxis-WearOS.apk') 'mock'
    Invoke-Scenario -Answer B -FailPrepare
    Assert-True ($events[-1] -eq 'prepare' -and !($events -match '^install ')) 'Installed despite failed preparation'
    Invoke-Scenario -Answer B -ChangeTarget
    Assert-True (!($events -match '^install ')) 'Installed after target changed'
    foreach ($choice in 'B','F','U') {
        Invoke-Scenario -Answer $choice -Existing:($choice -eq 'U')
        $install = @($events -match '^install -r -t .*Loxis-WearOS\.apk$')
        Assert-True ($install.Count -eq 1 -and $events[-1] -eq 'repair') "Missing installation or final repair for $choice"
        if ($choice -eq 'U') {
            Assert-True ('prepare' -notin $events -and !($events -match 'pm grant')) 'Update changed permissions or ran preparation'
        } else {
            Assert-True ('prepare' -in $events -and $events.IndexOf('prepare') -lt $events.IndexOf($install[0])) 'First install missed preparation'
            Assert-True ($events -match 'pm grant com.loxis.wear android.permission.WRITE_SECURE_SETTINGS') 'Missing required permission'
            Assert-True ([bool]($events -match 'READ_CONTACTS') -eq ($choice -eq 'F')) 'Unexpected contacts permission policy'
        }
    }
    Write-Host 'Unix watch setup offline tests passed'
} finally {
    [IO.Directory]::Delete($fixture, $true)
}
