# Offline regression tests. Load only the function definitions, never the setup flow.
$ErrorActionPreference = 'Stop'
$source = [IO.File]::ReadAllText((Join-Path $PSScriptRoot 'setup-watch.bat'))
$block = [regex]::Match($source, '(?ms)^###PS_CONNECT_BEGIN###\r?\n(.*?)\r?\n###PS_CONNECT_END###').Groups[1].Value
$statements = [scriptblock]::Create($block).Ast.EndBlock.Statements
$definitions = $statements |
    Where-Object { $_ -is [System.Management.Automation.Language.FunctionDefinitionAst] }
foreach ($fn in $definitions) {
    . ([scriptblock]::Create($fn.Extent.Text))
}

function Assert-True($Condition, $Message) {
    if (!$Condition) { throw $Message }
}

$bt = @'
Bluetooth manager
  State: ON
  Error: historical
  java.lang.IllegalStateException
  hadConnectError=false
  Bonded devices: 3
    XX:XX:XX:XX:01:02 [ DUAL ] 0x244404 Galaxy Buds4 Pro [ACL BR/EDR:Y LE:N]
       [BR/EDR UUIDs]: 0000110b-0000-1000-8000-00805f9b34fb
    XX:XX:XX:XX:03:04 [ DUAL ] 0x020c Phone [ACL BR/EDR:N LE:Y]
       [BR/EDR UUIDs]: 0000110a-0000-1000-8000-00805f9b34fb
       [LE UUIDs ]: 7905f431-b5ce-4e99-a40f-4b1e122d00d0
    XX:XX:XX:XX:05:06 [ DUAL ] 0x020c Phone [ACL BR/EDR:N LE:N]
  Devices in DB:
    XX:XX:XX:XX:07:08 0x7a020c
'@
$wcs = 'Companion address=00:11:22:33:03:04 Companion type=BLE Companion OS type=Android'
$legacyBt = @'
Bluetooth manager
  State: ON
  Bonded devices:
    02:00:00:00:00:15 [ DUAL ] iPhone 15
    00:11:22:33:00:01 [ CLASSIC ] Headphones
  Devices in DB:
'@
$legacyWcs = "Companion address=02:00:00:00:00:15 Companion type=BLE Companion OS type=iOS`nServer status: Started"
$legacyState = Parse-WatchCompanionState $legacyWcs $legacyBt
Assert-True ($legacyState.BondsComplete -and $legacyState.HasIphone) 'Wear OS 3 iPhone bond was missed'
Assert-True ((Get-CompanionStatus $legacyWcs $legacyBt (Get-Companion $legacyWcs) $legacyState) -eq 'iphone') 'Wear OS 3 iPhone companion was not verified'
$addressOnlyWcs = 'Companion address=02:00:00:00:00:15'
Assert-True ((Get-CompanionStatus $addressOnlyWcs $legacyBt $null (Parse-WatchCompanionState $addressOnlyWcs $legacyBt)) -eq 'iphone') 'Wear OS 3 companion without OS type was not verified'
$redactedLegacyWcs = "Companion address=<redacted> Companion type=BLE`nCompanion proxy [ 02:00:00:00:00:15 ] iPhone 15`nServer status=Started Companion set=true"
Assert-True ((Get-CompanionStatus $redactedLegacyWcs $legacyBt (Get-Companion $redactedLegacyWcs) (Parse-WatchCompanionState $redactedLegacyWcs $legacyBt)) -eq 'iphone') 'Wear OS 3 redacted companion address with proxy MAC was not verified'
Assert-True (!(Parse-WatchCompanionState $legacyWcs ($legacyBt -replace '\[ DUAL \] iPhone', '[ DUAL ] Speaker for iPhone')).HasIphone) 'An accessory mentioning iPhone was classified as an iPhone'
$parsed = Parse-WatchCompanionState $wcs $bt
Assert-True ($parsed.BondsComplete -and $parsed.BondedDevices.Count -eq 3) 'Incorrect Android 17 bond count'
Assert-True ($parsed.IphoneEntries.Count -eq 1 -and $parsed.CompanionEntry.IsIphone) 'LE UUID assigned to wrong device'
Assert-True ($parsed.CompanionEntry.IsConnected -and $parsed.BondedDevices[0].IsConnected) 'ACL state missed'
Assert-True (!$parsed.BondedDevices[2].IsConnected) 'Disconnected phone reported as connected'
$old = [pscustomobject]@{ Mac='00:11:22:33:05:06'; OS='Android'; Name='Other phone' }
Assert-True (Test-OldAndroid $old $bt) 'Old phone no longer recognized'
Assert-True (!(Test-OldAndroid ([pscustomobject]@{ Mac='00:11:22:33:01:02'; OS='Android'; Name='Buds' }) $bt)) 'Audio accessory eligible for unpair'
Assert-True (!(Test-OldAndroid ([pscustomobject]@{ Mac='00:11:22:33:03:04'; OS='Android'; Name='Phone' }) ($bt -replace 'LE:Y','LE:N'))) 'iPhone eligible despite Android OS mode'
Assert-True (!(Test-OldAndroid $old ($bt -replace '05:06(.*)LE:N','05:06$1LE:Y'))) 'Connected phone eligible for unpair'
Assert-True (!(Test-OldAndroid $old ($bt -replace 'Bonded devices: 3','Bonded devices: 4'))) 'Truncated inventory eligible for unpair'
Assert-True (!(Test-OldAndroid $old ($bt -replace '05:06 \[ DUAL \] 0x020c','05:06 [ DUAL ]'))) 'Unknown device class eligible for unpair'
Assert-True (!(Test-OldAndroid $old ($bt -replace 'XX:XX:XX:XX:05:06','AB:XX:XX:XX:05:06'))) 'Conflicting partially masked address eligible for unpair'
Assert-True (!(Test-OldAndroid $old ($bt -replace '01:02','05:06'))) 'Ambiguous masked address eligible for unpair'

Assert-True (!(Get-Companion "$wcs`nCompanion proxy [ AB:XX:XX:XX:03:04 ] Other phone")) 'Conflicting proxy name accepted'
$lostPhone = Parse-WatchCompanionState '' ($bt -replace '(?m)^.*03:04.*\r?\n','')
Assert-True (!(Test-OtherBondsKept $parsed $lostPhone)) 'Optional restart ignored missing iPhone'

$android16 = @'
AdapterProperties
  State: STATE_ON
  Bonded devices:
    XX:XX:XX:XX:01:02 [ DUAL ][ 0x244404 ] Audio device
    XX:XX:XX:XX:03:04 => XX:XX:XX:XX:XX:AB [ DUAL ][ 0x7a020c ] Phone
    XX:XX:XX:XX:XX:06 [ DUAL ][ 0x5a020c ] Android tablet
  Devices in DB:
    XX:XX:XX:XX:12:34 [ DUAL ][ 0x7a020c ]
'@
$android16 = $android16 -replace '\r?\n', "`r`n"
$android16Wcs = "Companion address=$($old.Mac) Companion type=BLE Companion OS type=Android`r`nCompanion proxy [ XX:XX:XX:XX:XX:06 ] Android tablet"
$android16Disconnected = "$android16Wcs`r`nCompanion connection state: DISCONNECTED"
$android16Iphone = 'Companion address=00:11:22:33:44:AB Companion type=BLE Companion OS type=iOS'
$parsed16 = Parse-WatchCompanionState $android16Wcs $android16
Assert-True ($parsed16.BondsComplete -and $parsed16.BondedDevices.Count -eq 3) 'Android 16 bracketed rows or BR/EDR alias broke the inventory'
Assert-True ($parsed16.HasIphone -and $parsed16.IphoneEntries.Count -eq 1 -and !$parsed16.IphoneEntries[0].IsConnected) 'Android 16 alias lost the iPhone or falsely implied a connection'
Assert-True ($parsed16.CompanionEntry.IsPhone -and !$parsed16.CompanionEntry.IsDisconnected) 'Class-only Android 16 row should not imply a disconnection'
$parsedAlias = Parse-WatchCompanionState $android16Iphone $android16
Assert-True ($parsedAlias.CompanionEntry.IsIphone -and $parsedAlias.CompanionEntry.Alias -eq 'XX:XX:XX:XX:XX:AB') 'Could not identify the iPhone by its BR/EDR alias'
$standalone = Parse-WatchCompanionState $android16Iphone ($android16 -replace 'XX:XX:XX:XX:03:04 =>', '=>')
Assert-True ($standalone.BondsComplete -and $standalone.CompanionEntry.IsIphone) 'Android 16 standalone alias was not parsed'
Assert-True (!(Test-OldAndroid (Get-Companion $android16Wcs) $android16)) 'Missing Android 16 disconnect evidence allowed removal'
Assert-True (Test-OldAndroid (Get-Companion $android16Disconnected) $android16) 'Confirmed disconnected Android companion was not eligible'
Assert-True (!(Test-OldAndroid (Get-Companion ($android16Disconnected -replace 'DISCONNECTED','CONNECTED')) $android16)) 'Connected Android 16 companion was eligible'
Assert-True (!(Test-OldAndroid (Get-Companion ($android16Disconnected -replace 'OS type=Android','OS type=unknown')) $android16)) 'Unknown companion OS allowed removal'
Assert-True (!(Test-OldAndroid (Get-Companion ($android16Disconnected -replace '00:11:22:33:05:06','00:11:22:33:05:20')) $android16)) 'Conflicting WearConnectivityService address allowed removal'
Assert-True (!(Test-OldAndroid (Get-Companion $android16Disconnected) ($android16 -replace 'Android tablet','Android tablet [ACL BR/EDR:N LE:Y]'))) 'Bluetooth connection was ignored'
Assert-True (!(Test-OldAndroid (Get-Companion $android16Disconnected) ($android16 -replace 'XX:XX:XX:XX:01:02','XX:XX:XX:XX:05:06'))) 'Android 16 last-octet collision allowed removal'
Assert-True (!(Test-OldAndroid (Get-Companion $android16Disconnected) ($android16 -replace 'XX:XX:XX:XX:XX:AB','XX:XX:XX:XX:XX:06'))) 'Collision with an alias allowed removal'
Assert-True (!(Test-OldAndroid (Get-Companion $android16Disconnected) ($android16 -replace '0x5a020c','0x244404'))) 'Android 16 audio device class allowed removal'
$audioTablet = $android16 -replace 'Android tablet', "Android tablet`r`n       [BR/EDR UUIDs]: 0000110b-0000-1000-8000-00805f9b34fb"
Assert-True (!(Test-OldAndroid (Get-Companion $android16Disconnected) $audioTablet)) 'Known audio sink UUID allowed removal despite the phone-class metadata'
$aliasTarget = $android16 -replace 'XX:XX:XX:XX:XX:06 \[','XX:XX:XX:XX:12:34 => XX:XX:XX:XX:XX:06 ['
Assert-True (!(Test-OldAndroid (Get-Companion $android16Disconnected) $aliasTarget)) 'Android 16 alias-only match allowed removal'

$sharedAddress = Parse-WatchCompanionState '' ($android16 -replace '(?m)^.*01:02.*\r?\n','' -replace 'XX:XX:XX:XX:03:04','XX:XX:XX:XX:XX:02' -replace 'XX:XX:XX:XX:XX:AB','XX:XX:XX:XX:XX:04')
Assert-True (!(Test-OtherBondsKept $parsed16 $sharedAddress $old.Mac)) 'One post-restart bond was counted as two original pairings'

$android17 = @'
  State: ON
  Bonded devices: 3
    XX:XX:XX:XX:01:02 (Public ) [ DUAL ] [0x244404] Headset
       [BR/EDR UUIDs]: 0000110b-0000-1000-8000-00805f9b34fb
       [LE UUIDs]:
    XX:XX:XX:XX:03:04 (Public ) => XX:XX:XX:XX:13:14 [ DUAL ] [0x5A020C] Phone [ACL BR/EDR:N LE:Y]
       [BR/EDR UUIDs]: 0000110a-0000-1000-8000-00805f9b34fb
       [LE UUIDs]:
          7905f431-b5ce-4e99-a40f-4b1e122d00d0
    XX:XX:XX:XX:05:06 (Public ) => XX:XX:XX:XX:15:16 (Public ) [ DUAL ] [0x5A020C] Tablet [ACL BR/EDR:N LE:N]
       [BR/EDR UUIDs]:
       [LE UUIDs]:
  Devices in DB:
    XX:XX:XX:XX:07:08 [ DUAL ] [0x7A020C]
'@
$parsed17 = Parse-WatchCompanionState $wcs $android17
Assert-True ($parsed17.BondsComplete -and $parsed17.BondedDevices.Count -eq 3) 'Android 17 counted aliases or UUID lists as bonds'
Assert-True ($parsed17.IphoneEntries.Count -eq 1 -and $parsed17.CompanionEntry.IsIphone -and $parsed17.CompanionEntry.IsPhone) 'Android 17 lost bracketed class or LE UUID'
Assert-True ($parsed17.CompanionEntry.IsConnected -and $parsed17.CompanionEntry.Alias -eq 'XX:XX:XX:XX:13:14') 'Android 17 lost public address alias or ACL'
Assert-True ($parsed17.BondedDevices[2].IsPhone -and $parsed17.BondedDevices[2].IsDisconnected) 'Android 17 disconnected phone not recognized'
Assert-True (Test-OldAndroid $old $android17) 'Eligible Android 17 companion missed'
Assert-True (!(Test-OldAndroid $old ($android17.Replace('LE:N','LE:Y')))) 'Connected Android 17 phone eligible'
Assert-True (!(Test-OldAndroid $old ($android17.Replace('devices: 3','devices: 4')))) 'Incomplete Android 17 list eligible'
Assert-True (!(Test-OldAndroid $old ($android17.Replace('[0x5A020C] Tablet','[0x5A020C Tablet')))) 'Malformed Android 17 class eligible'

# Opposite sides of one public/BR-EDR pair can be reported by different services.
$aliasWear = $wcs.Replace('03:04','13:14')
$tracked17 = "Tracked Companion Device: 00:11:22:33:03:04" + [Environment]::NewLine + $android17
function Get-TestStatus($Wear, $Bluetooth) {
    Get-CompanionStatus $Wear $Bluetooth (Get-Companion $Wear) (Parse-WatchCompanionState $Wear $Bluetooth)
}
Assert-True ((Get-TestStatus $aliasWear $tracked17) -eq 'iphone') 'Unique iPhone alias blocked installation'
Assert-True ((Get-TestStatus $wcs ($tracked17.Replace('00:11:22:33:03:04','00:11:22:33:13:14'))) -eq 'iphone') 'Reversed iPhone alias blocked installation'
Assert-True ((Get-TestStatus $aliasWear ($tracked17.Replace('00:11:22:33:03:04','00:11:22:33:05:06'))) -eq 'unknown') 'Conflicting tracked device accepted'
Assert-True ((Get-TestStatus $aliasWear ($tracked17.Replace('01:02','03:04'))) -eq 'unknown') 'Ambiguous tracked alias accepted'
Assert-True ((Get-TestStatus $wcs ($tracked17.Replace('00:11:22:33:03:04','AA:BB:CC:DD:03:04'))) -eq 'unknown') 'Conflicting full addresses sharing the same masked primary accepted'
Assert-True ((Get-TestStatus $aliasWear ($tracked17.Replace('00:11:22:33:03:04','AA:BB:CC:DD:13:14'))) -eq 'unknown') 'Conflicting full addresses sharing the same masked alias accepted'
Assert-True ((Get-TestStatus ($wcs.Replace('03:04','15:16')) ($tracked17.Replace('00:11:22:33:03:04','00:11:22:33:05:06'))) -eq 'unknown') 'Android alias mismatch allowed repair'
Assert-True ((Get-TestStatus $aliasWear ($tracked17.Replace('0000110a-','0000110b-'))) -eq 'unknown') 'Audio alias mistaken for an iPhone'

$classic = @'
Bonded devices:
  (Connected) XX:XX:XX:XX:11:22 0x007A020C
  XX:XX:XX:XX:33:44 00000000-deca-fade-deca-deafdecacafe
'@
$parsed = Parse-WatchCompanionState 'Companion proxy [ XX:XX:XX:XX:11:22 ] Phone' $classic
Assert-True ($parsed.IphoneEntries.Count -eq 2 -and $parsed.CompanionEntry.IsConnected) 'Legacy bond format regressed'
$wrapped = "Bonded devices: 1\n  XX:XX:XX:XX:11:22\n    [BR/EDR UUIDs]:\n       89d3502b-0f36-433a-8ef4-c502ad55f8dc" -replace '\\n',[Environment]::NewLine
Assert-True (Parse-WatchCompanionState '' $wrapped).HasIphone 'Wrapped BR/EDR UUID missed'
Assert-True (!(Parse-WatchCompanionState '' ($bt -replace 'devices: 3','devices: 0')).HasIphone) 'Ignored empty section'

function New-AdbReply([string]$Stdout = '', [string]$Stderr = '', [int]$Code = 0) {
    return [pscustomobject]@{
        Code = $Code
        Stdout = $Stdout.Trim()
        Stderr = $Stderr.Trim()
        Text = (($Stdout + "`n" + $Stderr).Trim())
    }
}

function Invoke-LoxisAdb($AdbArgs, $TimeoutMs) {
    Assert-True ($AdbArgs[0] -ceq '-s' -and $AdbArgs[1] -ceq 'watch._adb-tls-connect._tcp') 'Watch command missing the selected serial'
    return $script:mock
}

function Assert-Rejected($Tokens) {
    try { $null = Invoke-WatchCmd $Tokens } catch {
        if ($_.Exception.Message -like 'ADB failed during*') { return }
        throw
    }
    throw "Expected failure for $Tokens"
}
$dump = @('shell','dumpsys','bluetooth_manager')
$env:watchSerial = ''
try { $null = Invoke-WatchCmd $dump; throw 'Expected missing serial failure' } catch {
    Assert-True ($_.Exception.Message -eq 'No verified watch selected.') 'Missing serial reached adb'
}
$env:watchSerial = 'watch._adb-tls-connect._tcp'
$script:mock = New-AdbReply $bt
Assert-True ((Invoke-WatchCmd $dump) -eq $bt.Trim()) 'History in dumpsys triggered failure'
Assert-Rejected @('shell','pm','grant')
$script:mock = New-AdbReply $bt -Code 1
Assert-Rejected $dump
foreach ($history in @('Error: historical', 'Exception occurred', 'java.lang.IllegalStateException', 'hadConnectError=false')) {
    $script:mock = New-AdbReply ($history + "`n" + $bt)
    Assert-True ((Invoke-WatchCmd $dump) -like "$history*") 'Leading history in dumpsys triggered failure'
}
foreach ($errorLine in @('Can''t find service: WearConnectivityService', 'Permission Denial: dumpsys', 'adb.exe: more than one device/emulator', 'error: device offline')) {
    $script:mock = New-AdbReply $errorLine
    Assert-Rejected $dump
}
foreach ($errorLine in @('adb.exe: device offline', 'error: device unauthorized')) {
    $script:mock = New-AdbReply $bt $errorLine
    Assert-Rejected $dump
}

# Run the real Repair branch with a mocked transport, keystrokes and clock. Replace
# its terminal exit statements so every outcome can be checked in the same process.
$flow = $statements | Where-Object { $_ -is [System.Management.Automation.Language.IfStatementAst] -and $_.Extent.Text.StartsWith('if ($env:probeMode -in @(''prepare'',''repair''))') }
$repair = [scriptblock]::Create(($flow.Extent.Text -replace '(?m)^([ \t]*)exit ([01])(?=\r?$)', '$1return $2'))
$env:probeMode = 'repair'
$env:selfBat = Join-Path $PSScriptRoot 'setup-watch.bat'
$script:before = $bt -replace 'XX:XX:XX:XX:03:04','00:11:22:33:03:04'
$script:after = $script:before -replace '(?m)^.*05:06.*\r?\n','' -replace 'Bonded devices: 3','Bonded devices: 2'
$script:events = New-Object 'Collections.Generic.List[string]'
$expectedCycle = 'disable.*STATE_OFF.*sleep 2.*enable.*STATE_ON.*sync'
Add-Type -AssemblyName System.IO.Compression

# Keep actual persisted verification files isolated from real watch setup.
$mockRoot = Join-Path ([IO.Path]::GetTempPath()) ('loxis-mock-' + [guid]::NewGuid().ToString('N'))
if ($IsLinux -or $IsMacOS) {
    $env:HOME = $mockRoot
} else {
    $env:LOCALAPPDATA = $mockRoot
}
$mockPath = Get-PendingPath 'WATCHTEST123'
function Reset-RepairMock {
    if ([IO.File]::Exists($mockPath)) { [IO.File]::Delete($mockPath) }
    $script:events.Clear()
    $script:watchBoot = $null
    $script:accepted = 'true'
    $script:cycleCode = 0
    $script:verificationDump = $script:after
    $script:postBootDump = $script:after
    $script:postBootCompanion = 'Companion address=00:11:22:33:03:04 Companion type=BLE Companion OS type=iOS'
    $script:preBootCompanion = "Error: historical`nCompanion address=$($old.Mac) Companion type=BLE Companion OS type=Android`nCompanion proxy [ XX:XX:XX:XX:05:06 ] Other phone"
    $script:startWithIphone = $false
    $script:watchSdk = '37'
    $script:osMode = '1'
    $script:ignoreOsModeWrite = $false
    $script:runtime = '1'
    $script:runtimeAfterReboot = '3'
    $script:ignoreRuntimeWrite = $false
    $script:ignorePostBootRuntimeWrite = $false
    $script:respondAfterReboot = $true
    $script:postBootSerial = 'WATCHTEST123'
    $script:booted = $false
    $script:confirmation = 'FORGET'
}

function Read-LoxisLine($Label) {
    if ($Label -eq 'FORGET or Enter') { return $script:confirmation }
    throw "Unexpected prompt: $Label"
}

function Start-Sleep($Seconds, $Milliseconds) { $script:events.Add("sleep $Seconds") }

function Invoke-LoxisAdb($AdbArgs, $TimeoutMs) {
    Assert-True ($AdbArgs[0] -ceq '-s' -and $AdbArgs[1] -ceq $env:watchSerial) 'Repair called another device'
    $command = $AdbArgs[2..($AdbArgs.Count - 1)] -join ' '
    switch -Regex ($command) {
        '^shell pm list features$' { return (New-AdbReply 'feature:android.hardware.type.watch') }
        '^shell cat /proc/' {
            if ($script:booted) { return (New-AdbReply '11111111-eeee-aaaa-8888-dddddddddddd') }
            return (New-AdbReply '00000000-eeee-aaaa-8888-dddddddddddd')
        }
        '^shell pm path' { return (New-AdbReply) }
        '^shell getprop ro.build.version.sdk$' { return (New-AdbReply $script:watchSdk) }
        '^shell getprop ro.serialno$' {
            if ($script:booted) { return (New-AdbReply $script:postBootSerial) }
            return (New-AdbReply 'WATCHTEST123')
        }
        '^shell getprop sys.boot_completed$' {
            return (New-AdbReply '1')
        }
        '^shell settings get global wear_connectivity_runtime_type$' {
            if ($script:booted) {
                $script:events.Add('runtime-postboot')
                return (New-AdbReply $script:runtimeAfterReboot)
            }
            return (New-AdbReply $script:runtime)
        }
        '^shell settings get global paired_device_os_type$' { return (New-AdbReply $script:osMode) }
        '^shell settings get global ' { return (New-AdbReply '1') }
        '^shell settings put global paired_device_os_type [12]$' {
            $script:events.Add("os-mode-$($AdbArgs[-1])")
            if (!$script:ignoreOsModeWrite) { $script:osMode = $AdbArgs[-1] }
            return (New-AdbReply)
        }
        '^shell settings put global wear_connectivity_runtime_type 3$' {
            if ($script:booted) {
                $script:events.Add('runtime-3-postboot')
                if (!$script:ignorePostBootRuntimeWrite) { $script:runtimeAfterReboot = '3' }
            } else {
                $script:events.Add('runtime-3')
                if (!$script:ignoreRuntimeWrite) { $script:runtime = '3' }
            }
            return (New-AdbReply)
        }
        '^shell sync$' { return (New-AdbReply) }
        '^shell dumpsys WearConnectivityService$' {
            if ($script:booted) {
                $script:events.Add('companion-postboot')
                return (New-AdbReply $script:postBootCompanion)
            }
            if ($script:startWithIphone) { return (New-AdbReply $script:postBootCompanion) }
            return (New-AdbReply $script:preBootCompanion)
        }
        '^shell dumpsys bluetooth_manager$' {
            if ($script:booted) {
                $script:events.Add('verify-postboot')
                return (New-AdbReply $script:postBootDump)
            }
            if ($script:startWithIphone) { return (New-AdbReply $script:after) }
            if (!$script:events.Contains('cycle')) { return (New-AdbReply $script:before) }
            $script:events.Add('verify')
            return (New-AdbReply $script:verificationDump)
        }
        '^push ' {
            $archive = [IO.Compression.ZipArchive]::new([IO.File]::OpenRead($AdbArgs[3]))
            try {
                Assert-True ($archive.Entries.Count -eq 1 -and $archive.Entries[0].Name -eq 'classes.dex') 'Wrong embedded helper archive'
                $reader = [IO.StreamReader]::new($archive.Entries[0].Open(), [Text.Encoding]::ASCII)
                try {
                    $dex = $reader.ReadToEnd()
                    Assert-True ($dex.StartsWith("dex`n") -and $dex.Contains('LUnpair;') -and $dex.Contains('removeBond')) 'Wrong embedded helper dex'
                } finally { $reader.Dispose() }
            } finally { $archive.Dispose() }
            Assert-True ($source.Contains('targetMac.equalsIgnoreCase(dev.getAddress())')) 'Missing address guard in embedded helper source'
            return (New-AdbReply)
        }
        '^shell chmod |^shell rm ' { return (New-AdbReply) }
        '^shell CLASSPATH=.+ app_process /system/bin Unpair ' {
            Assert-True ($AdbArgs[-1] -ceq $old.Mac) 'Helper asked to remove the wrong MAC'
            $script:events.Add('unpair')
            return (New-AdbReply "removeBond($($old.Mac)) -> $script:accepted")
        }
        '^shell status=0;' {
            Assert-True ($command -match $expectedCycle) 'Bluetooth disable, pause, enable and sync in wrong order'
            Assert-True (($script:events -join ',') -match 'unpair,sleep 5$') 'Bluetooth restarted before the five-second save window'
            $script:events.Add('cycle')
            return (New-AdbReply -Code $script:cycleCode)
        }
        '^shell cmd bluetooth_manager enable$' { return (New-AdbReply) }
        '^reboot$' {
            $script:events.Add('reboot')
            $script:booted = $script:respondAfterReboot
            return (New-AdbReply)
        }
        default { throw "Unexpected mocked adb command: $command" }
    }
}

$modernAfter = $script:after
foreach ($ignoreWrite in @($false, $true)) {
    Reset-RepairMock
    $script:watchSdk = '30'
    $script:startWithIphone = $true
    $script:postBootCompanion = $legacyWcs
    $script:after = $legacyBt
    $script:ignoreOsModeWrite = $ignoreWrite
    $expectedResult = if ($ignoreWrite) { 1 } else { 0 }
    Assert-True ((& $repair) -eq $expectedResult -and $script:events.Contains('os-mode-2') -and
        !$script:events.Contains('unpair') -and !$script:events.Contains('reboot')) 'Wear OS 3 repair failed to enforce or verify iOS mode'
}
$script:after = $modernAfter
Reset-RepairMock
$script:watchSdk = '31'
$script:osMode = '2'
$script:startWithIphone = $true
$script:postBootCompanion += "`nServer status: Started"
Assert-True ((& $repair) -eq 0 -and $script:events.Contains('os-mode-1') -and !$script:events.Contains('reboot')) 'API 31 repair failed to restore Android mode'

Reset-RepairMock
Assert-True ((& $repair) -eq 0) 'Verified removal should complete'
Assert-True (($script:events -join ',') -match 'runtime-3.*unpair,sleep 5,cycle.*verify.*reboot.*verify-postboot') 'Repair skipped runtime, removal, or post-reboot verification'
Assert-True ($script:events.Contains('runtime-postboot') -and $script:events.Contains('companion-postboot')) 'Repair skipped runtime or companion readback after reboot'

foreach ($badDump in @($script:before, ($script:after -replace 'devices: 2','devices: 3'), ($script:after -replace 'State: ON','State: OFF'), ($script:after -replace '00:11:22:33:03:04','00:22:33:44:03:04'))) {
    Reset-RepairMock
    $script:verificationDump = $badDump
    Assert-True ((& $repair) -eq 1 -and $script:events.Contains('verify') -and !$script:events.Contains('reboot')) 'Repair rebooted on incomplete or failed verification'
}

Reset-RepairMock
$script:cycleCode = 1
Assert-True ((& $repair) -eq 1 -and !$script:events.Contains('reboot')) 'Repair rebooted after a failed Bluetooth restart or sync'
Reset-RepairMock
$script:accepted = 'false'
Assert-True ((& $repair) -eq 1 -and $script:events.Contains('unpair') -and !$script:events.Contains('cycle')) 'Repair continued after the helper rejected removal'

Reset-RepairMock
$script:ignoreRuntimeWrite = $true
Assert-True ((& $repair) -eq 1 -and $script:events.Contains('runtime-3') -and !$script:events.Contains('unpair')) 'Repair ignored a setting that failed to stick'

Reset-RepairMock
$script:confirmation = ''
Assert-True ((& $repair) -eq 1 -and !$script:events.Contains('unpair') -and !$script:events.Contains('reboot')) 'Declining removal must preserve the old bond and leave repair incomplete'

Reset-RepairMock
$script:postBootDump = $script:before
Assert-True ((& $repair) -eq 1 -and $script:events.Contains('verify-postboot')) 'Repair accepted an Android bond that returned after reboot'

Reset-RepairMock
$script:postBootCompanion = "Companion address=$($old.Mac) Companion type=BLE Companion OS type=Android"
Assert-True ((& $repair) -eq 1 -and $script:events.Contains('companion-postboot')) 'Repair accepted a stale registered Android companion without a bond'

Reset-RepairMock
$script:postBootDump = $script:after -replace '(?m)^.*01:02.*\r?\n.*\[BR/EDR UUIDs\].*\r?\n','' -replace 'Bonded devices: 2','Bonded devices: 1'
Assert-True ((& $repair) -eq 1 -and $script:events.Contains('verify-postboot')) 'Repair accepted a lost accessory after reboot'

Reset-RepairMock
$script:runtimeAfterReboot = '1'
Assert-True ((& $repair) -eq 0 -and $script:events.Contains('runtime-3-postboot')) 'Repair failed to restore reverted runtime after reboot'

Reset-RepairMock
$script:runtimeAfterReboot = '1'
$script:ignorePostBootRuntimeWrite = $true
Assert-True ((& $repair) -eq 1 -and $script:events.Contains('runtime-3-postboot')) 'Repair accepted a post-reboot setting that failed to stick'

Reset-RepairMock
$script:respondAfterReboot = $false
Assert-True ((& $repair) -eq 1 -and $script:events.Contains('reboot') -and !$script:events.Contains('verify-postboot')) 'Repair accepted an unconfirmed restart'

Reset-RepairMock
$script:postBootSerial = 'ANOTHERWATCH'
Assert-True ((& $repair) -eq 1 -and $script:events.Contains('reboot') -and !$script:events.Contains('runtime-postboot')) 'Repair trusted a different watch after reboot'
$env:probeMode = 'prepare'
Reset-RepairMock
$script:respondAfterReboot = $false
Assert-True ((& $repair) -eq 1 -and [IO.File]::Exists($mockPath)) 'Missing restart record'
if ($IsLinux -or $IsMacOS) {
    $folder = [IO.Path]::GetDirectoryName($mockPath)
    Assert-True ([int][IO.File]::GetUnixFileMode($folder) -eq 448) 'Expected 0700 restart folder'
    Assert-True ([int][IO.File]::GetUnixFileMode($mockPath) -eq 384) 'Expected 0600 restart record'
    [IO.File]::SetUnixFileMode($mockPath,[IO.UnixFileMode]'UserRead,UserWrite,OtherRead')
    $rejected = $false
    try { Read-PendingRestart $mockPath } catch { $rejected = $_.Exception.Message -match '0600' }
    Assert-True $rejected 'Accepted a publicly readable restart record'
    [IO.File]::SetUnixFileMode($mockPath,[IO.UnixFileMode]'UserRead,UserWrite')
}
$env:watchSerial = '192.168.1.50:40123'
$script:watchBoot = $null
$script:events.Clear()
Assert-True ((& $repair) -eq 1 -and !$script:events.Contains('unpair')) 'Same boot accepted after reconnect'
$script:booted = $true
$script:watchBoot = $null
$script:postBootDump = $script:before
Assert-True ((& $repair) -eq 1 -and [IO.File]::Exists($mockPath)) 'Returned unregistered Android bond accepted'
$script:watchBoot = $null
$script:postBootDump = $script:after
Assert-True ((& $repair) -eq 0 -and ![IO.File]::Exists($mockPath) -and !$script:events.Contains('reboot')) 'Reconnect did not complete verification'

Reset-RepairMock
$script:startWithIphone = $true
$script:watchSdk = '36'
Assert-True ((& $repair) -eq 0 -and $script:events.Contains('runtime-3') -and !$script:events.Contains('reboot')) 'First setup interrupted a valid iPhone pairing or did not set runtime 3'
Reset-RepairMock
Assert-True ((& $repair) -eq 0 -and $script:events.Contains('verify-postboot')) 'First setup missed post-reboot companion verification'
Reset-RepairMock
$script:confirmation = ''
Assert-True ((& $repair) -eq 1 -and !$script:events.Contains('unpair')) 'First setup proceeded without consent to remove the old phone'

# Run the Android 16 case through the real Repair branch with the same fake transport.
$env:probeMode = 'repair'
$script:before = $android16
$script:after = $android16 -replace '(?m)^.*:06 \[ DUAL \].*\r?\n',''
Reset-RepairMock
$script:watchSdk = '36'
$script:preBootCompanion = $android16Wcs
Assert-True ((& $repair) -eq 1 -and !$script:events.Contains('unpair')) 'Android 16 Repair removed a device without confirmed disconnect'
Reset-RepairMock
$script:watchSdk = '36'
$script:preBootCompanion = $android16Disconnected
$script:postBootCompanion = $android16Iphone
$output16 = & $repair 6>&1
Assert-True ($output16[-1] -eq 0 -and $script:events.Contains('unpair') -and $script:events.Contains('verify-postboot')) 'Verified Android 16 Repair did not finish'
Assert-True (($output16 -join '`n') -match 'Settings > Bluetooth and turn Bluetooth off, then on') 'Missing post-restart iPhone reconnection hint'

# Exercise the same batch instructions that gate APK installation, with no ADB calls.
$installGate = [regex]::Match($source, '(?ms)^:installOnWatch\r?\n(.*?)^call :step "4/5" "Installing / Updating Loxis on Watch"').Groups[1].Value
$prepareGate = [regex]::Match($source, '(?ms)^:prepareFirstInstall\r?\n(.*?)^:probeAdb\r?$').Groups[1].Value
Assert-True ($installGate -and $prepareGate) 'Could not extract first-install batch gate'
if (!($IsLinux -or $IsMacOS)) {
$mockBatch = Join-Path $env:LOCALAPPDATA 'install-gate.bat'
$batch = @"
@echo off
setlocal EnableExtensions EnableDelayedExpansion
set "installedVer="
if "%~1"=="installed" set "installedVer=1.0.0"
set "probeExit=%~2"
${installGate}echo APK_INSTALL
exit /b 0
:prepareFirstInstall
${prepareGate}:probeAdb
if not "!probeMode!"=="prepare" exit /b 9
echo PREPARE
exit /b !probeExit!
:failed
exit /b 1
"@
[IO.File]::WriteAllText($mockBatch, ($batch -replace '\r?\n', "`r`n"), [Text.Encoding]::ASCII)
$gateOutput = & $mockBatch 'fresh' '0'
Assert-True ($LASTEXITCODE -eq 0 -and ($gateOutput -join ',') -match 'PREPARE,APK_INSTALL') 'First install skipped or delayed mandatory preparation'
$gateOutput = & $mockBatch 'fresh' '1'
Assert-True ($LASTEXITCODE -eq 1 -and 'PREPARE' -in $gateOutput -and 'APK_INSTALL' -notin $gateOutput) 'First install proceeded after failed preparation'
$gateOutput = & $mockBatch 'installed' '1'
Assert-True ($LASTEXITCODE -eq 0 -and 'APK_INSTALL' -in $gateOutput -and 'PREPARE' -notin $gateOutput) 'Existing installation unexpectedly ran first-install preparation'
[IO.File]::Delete($mockBatch)
[IO.Directory]::Delete([IO.Path]::GetDirectoryName($mockPath))
[IO.Directory]::Delete((Join-Path $env:LOCALAPPDATA 'Loxis'))
} else {
    [IO.Directory]::Delete([IO.Path]::GetDirectoryName($mockPath))
}

[IO.Directory]::Delete($mockRoot)
Write-Host 'setup-watch offline tests passed'
