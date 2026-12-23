# Health preview installer: paired wireless ADB only. Does not change permissions.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Device,
    [Parameter(Mandatory)][string]$Apk,
    [string]$Adb = 'adb'
)
$ErrorActionPreference = 'Stop'
if ($Device -notmatch '^(?:[A-Za-z0-9][A-Za-z0-9.-]*|\[[A-Fa-f0-9:]+\]):([0-9]{1,5})$' -or [int]$Matches[1] -notin (1..65535)) { throw 'Use a paired watch host:port (the connection port, not the pairing port).' }
$path = (Resolve-Path -LiteralPath $Apk).ProviderPath
if (!(Test-Path -LiteralPath $path -PathType Leaf) -or [IO.Path]::GetExtension($path) -ne '.apk') { throw 'Specify a signed Loxis .apk.' }
& $Adb connect $Device
if ($LASTEXITCODE -ne 0) { throw 'Connection failed.' }
$state = & $Adb -s $Device get-state
if ($LASTEXITCODE -ne 0 -or ($state -join '').Trim() -cne 'device') { throw 'Watch not connected or not authorized.' }
$features = & $Adb -s $Device shell pm list features
if ($LASTEXITCODE -ne 0 -or !($features -match '^feature:android\.hardware\.type\.watch\s*$')) { throw 'Selected device is not a watch.' }
& $Adb -s $Device install -r $path
if ($LASTEXITCODE -ne 0) { throw 'Update failed. Do not uninstall to work around signing errors.' }
Write-Output 'Installed. Open Loxis > Loxis Health to opt in on your watch. Battery and permissions were not changed.'
