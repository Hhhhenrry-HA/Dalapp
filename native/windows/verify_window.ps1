#requires -Version 7.2
# Exercise the installed shortcuts in a fresh GitHub-hosted Windows profile.
param([Parameter(Mandatory)][string]$ExpectedHome)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
if (!$IsWindows -or $env:GITHUB_ACTIONS -ne 'true' -or
    $env:RUNNER_ENVIRONMENT -ne 'github-hosted' -or
    $env:GITHUB_EVENT_NAME -ne 'workflow_dispatch' -or
    $env:DALAPP_VERIFY_TARGET -notin 'joint-candidate', 'joint-recheck') {
    throw 'Disposable Windows joint runner only'
}
$programs = [Environment]::GetFolderPath('Programs')
$startup = [Environment]::GetFolderPath('Startup')
$install = Join-Path $env:LOCALAPPDATA 'Programs\Dalapp Desktop'
$desktop = Join-Path $install 'dalapp.exe'
$resident = Join-Path $install 'dalapp-host.exe'
$root = Join-Path $env:LOCALAPPDATA 'Dalapp\Native\resident'

function Shortcut([string]$folder, [string]$arguments) {
    $path = Join-Path $folder 'Dalapp Desktop.lnk'
    if (!(Test-Path -LiteralPath $path -PathType Leaf)) { throw "Missing shortcut in $folder" }
    $link = (New-Object -ComObject WScript.Shell).CreateShortcut($path)
    if ($link.TargetPath -ne $desktop -or $link.Arguments -cne $arguments) {
        throw "Wrong shortcut in $folder"
    }
    return $path
}

function Instance([string]$image) {
    $name = [IO.Path]::GetFileNameWithoutExtension($image)
    $found = @([Diagnostics.Process]::GetProcessesByName($name) | Where-Object { $_.Path -eq $image })
    if ($found.Count -gt 1) { throw "Multiple instances of $name" }
    if ($found.Count) { return $found[0] }
}

function Await-State([string]$stage, [scriptblock]$condition) {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    while ($timer.Elapsed.TotalSeconds -lt 45) {
        if (& $condition) { return }
        Start-Sleep -Milliseconds 250
    }
    throw "Desktop did not reach $stage"
}

function Confirm-Resident {
    if ($owner.HasExited -or (Instance $resident).Id -ne $owner.Id) {
        throw 'The original resident was lost'
    }
    $hello = & $resident identify $root | ConvertFrom-Json
    if ($hello.ok.home -cne $ExpectedHome) { throw 'The desktop connected to a different home' }
}

function Shown {
    $window.Refresh()
    if ($window.HasExited) { throw 'Original window process exited' }
    return $window.MainWindowHandle -ne [IntPtr]::Zero
}

$login = Shortcut $startup '--login'
$open = Shortcut $programs ''
if ((Instance $desktop) -or (Instance $resident)) { throw 'Unexpected running desktop' }
Invoke-Item -LiteralPath $login
try {
    Await-State 'background startup' { (Instance $desktop) -and (Instance $resident) }
    $window = Instance $desktop
    $owner = Instance $resident
    Await-State 'WebView2 startup' {
        Get-CimInstance Win32_Process -Filter "Name = 'msedgewebview2.exe' AND ParentProcessId = $($window.Id)"
    }
    Confirm-Resident
    if (Shown) { throw 'A login launch unexpectedly opened the desktop' }
    Invoke-Item -LiteralPath $open
    Await-State 'visible window' { Shown }
    $first = $window.MainWindowHandle
    Confirm-Resident
    if (!$window.CloseMainWindow()) { throw 'Could not close desktop window' }
    Await-State 'hidden window' { !(Shown) }
    Confirm-Resident
    Invoke-Item -LiteralPath $open
    Await-State 'reopened window' { Shown }
    if ($window.MainWindowHandle -ne $first) { throw 'The window was replaced' }
    Confirm-Resident
    & $desktop --close-window
    Await-State 'desktop exit' { $window.HasExited }
    & $desktop --stop-existing
    Await-State 'owner exit' { $owner.HasExited }
} finally {
    # The outer installer also performs its normal, scoped shutdown on removal.
    if ($window) { $window.Dispose() }
    if ($owner) { $owner.Dispose() }
}
