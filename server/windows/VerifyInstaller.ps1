# Inspect the compiled MSI, not the WiX source. Never install, register or launch the package here.
param([Parameter(Mandatory)][string]$Package, [Parameter(Mandatory)][string]$Image,
      [Parameter(Mandatory)][string]$MainClass, [Parameter(Mandatory)][string]$DesktopClass,
      [Parameter(Mandatory)][string]$Wix)
$ErrorActionPreference = 'Stop'
function FileDigest([string]$Path) {
    $stream = [IO.File]::OpenRead($Path)
    $hash = [Security.Cryptography.SHA256]::Create()
    try { [Convert]::ToBase64String($hash.ComputeHash($stream)) }
    finally { $hash.Dispose(); $stream.Dispose() }
}
$msi = (Resolve-Path -LiteralPath $Package).Path
$imageRoot = (Resolve-Path -LiteralPath $Image).Path
$workspace = Join-Path (Split-Path -Parent $imageRoot) ('inspect-' + [guid]::NewGuid())
$null = New-Item -ItemType Directory -Path $workspace
try {
    $data = Join-Path $workspace 'payload'
    $source = Join-Path $workspace 'package.wxs'
    & $Wix msi decompile $msi -x $data -o $source
    if ($LASTEXITCODE) { throw 'Could not extract the installer' }
    $xml = [xml]::new()
    $xml.Load($source)
    $packageNode = $xml.Wix.Package
    if ($packageNode.Scope -ne 'perUser') { throw 'Machine-wide installation' }
    $app = $packageNode.SelectSingleNode(".//*[@Id='DalappFolder']")
    if ($app.Name -ne 'Dalapp' -or $app.ParentNode.Name -ne 'Programs' -or $app.ParentNode.ParentNode.Id -ne 'LocalAppDataFolder') {
        throw 'Application and private data were not separated'
    }
    $entry = $packageNode.SelectSingleNode(".//*[@Id='StartHost']")
    $cmd = '-cp "[DalappFolder]lib\*" ' + $MainClass + ' serve'
    $exe = '[DalappFolder]runtime\bin\javaw.exe'
    if ($entry.Directory -ne 'StartupFolder' -or $entry.Arguments -cne $cmd -or $entry.Target -cne $exe -or $entry.WorkingDirectory -ne 'DalappFolder') {
        throw 'Login would not start the bundled host'
    }
    $window = $packageNode.SelectSingleNode(".//*[@Id='OpenWindow']")
    if ($window.Directory -ne 'ProgramMenuFolder' -or $window.Target -cne $exe -or $window.WorkingDirectory -ne 'DalappFolder' -or
        $window.Arguments -cne ('-cp "[DalappFolder]lib\*" ' + $DesktopClass + ' ' + $MainClass)) {
        throw 'Start menu does not open the desktop client'
    }
    $productIcon = $packageNode.SelectSingleNode(".//*[@Id='ARPPRODUCTICON']").Value
    $icon = $packageNode.SelectSingleNode(".//*[local-name()='Icon' and @Id='$productIcon']")
    if (!$icon -or $window.Icon -cne $productIcon -or $entry.Icon -cne $productIcon) {
        throw 'Start menu, startup and installed apps must use the same embedded application icon'
    }
    $appId = $window.SelectSingleNode("./*[local-name()='ShortcutProperty' and @Key='System.AppUserModel.ID']")
    if ($appId.Value -cne $DesktopClass.Substring(0, $DesktopClass.LastIndexOf('.'))) {
        throw 'Taskbar identity does not match the desktop application'
    }
    $start = $packageNode.SelectSingleNode(".//*[@Id='StartHostNow']")
    $schedule = $packageNode.SelectSingleNode(".//*[@Action='StartHostNow']")
    if ($start.ExeCommand -cne ('"' + $exe + '" ' + $cmd) -or $schedule.After -ne 'InstallFinalize' -or $schedule.Condition -ne 'NOT Installed AND NOT REMOVE') {
        throw 'First start is not restricted to a completed installation'
    }
    $expected = @{}
    foreach ($file in [IO.Directory]::EnumerateFiles($imageRoot, '*', 'AllDirectories')) {
        $expected.Add($file.Substring($imageRoot.Length + 1), (FileDigest $file))
    }
    $count = $expected.Count
    foreach ($file in $packageNode.SelectNodes(".//*[local-name()='File']")) {
        $parent = $file.ParentNode.ParentNode
        $relative = $file.Name
        while ($parent -and $parent.Id -ne 'DalappFolder') {
            if ($parent.LocalName -ne 'Directory') { throw "File outside image: $relative" }
            $relative = $parent.Name + '\' + $relative
            $parent = $parent.ParentNode
        }
        $payload = Join-Path $data ('File\' + $file.Id)
        if (!$parent -or !$expected.ContainsKey($relative) -or (FileDigest $payload) -cne $expected[$relative]) {
            throw "Unexpected installer file: $relative"
        }
        $expected.Remove($relative)
    }
    if ($expected.Count -ne 0) { throw 'Installer omitted image files' }
    Write-Output "MSI: $count files identical to tested image; application location, first start and login shortcut OK"
} finally {
    $resolved = (Resolve-Path -LiteralPath $workspace).Path
    if ($resolved -cne $workspace -or (Split-Path -Parent $resolved) -cne (Split-Path -Parent $imageRoot) -or
        (Split-Path -Leaf $resolved) -notmatch '^inspect-[0-9a-f-]{36}$') { throw 'Unexpected extraction directory' }
    Remove-Item -LiteralPath $resolved -Recurse -Force
}
