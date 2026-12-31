#requires -Version 7.2
# Exercise the installed shortcuts in a fresh GitHub-hosted Windows profile.
param([Parameter(Mandatory)][string]$ExpectedHome)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
if (!$IsWindows -or $env:GITHUB_ACTIONS -ne 'true' -or
    $env:RUNNER_ENVIRONMENT -ne 'github-hosted' -or
    ($env:GITHUB_EVENT_NAME -ne 'workflow_dispatch' -and
        !($env:GITHUB_EVENT_NAME -eq 'push' -and $env:GITHUB_REF -eq 'refs/heads/main')) -or
    $env:DALAPP_VERIFY_TARGET -notin 'joint-candidate', 'joint-recheck') {
    throw 'Disposable Windows joint runner only'
}
# MainWindowHandle picks the first visible top-level HWND, including
# notification-area helpers. Track the parent of the native snap button
# through all three states, and record any other visible window classes.
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
using System.Text;
public static class DesktopWindow {
    delegate bool Visit(IntPtr handle, IntPtr arg);
    [DllImport("user32")] static extern bool EnumWindows(Visit visitor, IntPtr arg);
    [DllImport("user32")] static extern uint GetWindowThreadProcessId(IntPtr hwnd, out uint pid);
    [DllImport("user32", CharSet=CharSet.Unicode)]
    static extern IntPtr FindWindowEx(IntPtr parent, IntPtr after, string type, string title);
    [DllImport("user32", CharSet=CharSet.Unicode)]
    static extern int GetClassName(IntPtr hwnd, StringBuilder name, int capacity);
    [DllImport("user32")] public static extern bool IsWindowVisible(IntPtr hwnd);
    [DllImport("user32")] static extern bool PostMessageW(IntPtr hwnd, uint msg, IntPtr wp, IntPtr lp);
    public static IntPtr Find(uint owner, bool trace) {
        IntPtr main = IntPtr.Zero;
        int count = 0;
        bool dialog = false;
        EnumWindows((hwnd, _) => {
            GetWindowThreadProcessId(hwnd, out uint pid);
            if (pid != owner) return true;
            bool caption = FindWindowEx(hwnd, IntPtr.Zero, "DalappSnapOverlay", null) != IntPtr.Zero;
            if (caption) { main = hwnd; count++; }
            if (IsWindowVisible(hwnd)) {
                var name = new StringBuilder(256);
                GetClassName(hwnd, name, name.Capacity);
                if (trace) Console.WriteLine($"visible: {name}, main={caption}");
                if (name.ToString() == "#32770") dialog = true;
            }
            return true;
        }, IntPtr.Zero);
        if (dialog || count > 1) throw new Exception("Unexpected dialog or duplicate main window");
        return main;
    }
    public static bool Close(uint pid, IntPtr hwnd) =>
        hwnd != IntPtr.Zero && Find(pid, true) == hwnd &&
        PostMessageW(hwnd, 0x0010, IntPtr.Zero, IntPtr.Zero);
}
'@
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
    if ($window.HasExited -or [DesktopWindow]::Find($window.Id, $false) -ne $first) {
        throw 'Original desktop window was lost or replaced'
    }
    return [DesktopWindow]::IsWindowVisible($first)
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
    Await-State 'native caption' { [DesktopWindow]::Find($window.Id, $false) -ne [IntPtr]::Zero }
    $first = [DesktopWindow]::Find($window.Id, $true)
    Confirm-Resident
    if (Shown) { throw 'A login launch unexpectedly opened the desktop' }
    Invoke-Item -LiteralPath $open
    Await-State 'visible window' { Shown }
    Confirm-Resident
    if (![DesktopWindow]::Close($window.Id, $first)) { throw 'Could not close desktop window' }
    Await-State 'hidden window' { !(Shown) }
    Confirm-Resident
    Invoke-Item -LiteralPath $open
    Await-State 'reopened window' { Shown }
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
