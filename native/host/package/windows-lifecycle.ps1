<#
.SYNOPSIS
Per-user Windows lifecycle driver for the installed native `dalapp-host.exe` (W1).

.DESCRIPTION
Manages per-user installation, HKCU login autostart, single-writer start/locate,
explicit shutdown, and uninstall that preserves user data under the home root.
Never requires administrator privileges and never auto-executes during builds.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [ValidateSet('Install', 'Start', 'Status', 'Stop', 'Uninstall')]
    [string]$Action,

    [string]$SourceExe,

    [string]$InstallDir = (Join-Path $env:LOCALAPPDATA 'Dalapp\host'),

    [string]$HomeRoot = (Join-Path $env:LOCALAPPDATA 'Dalapp\home'),

    [switch]$EnableAutostart,

    [ValidateRange(100, 600000)]
    [int]$ActionTimeoutMs = 10000
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$RunKeyPath = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
$RunValueName = 'DalappHost'

function Resolve-InstalledExe {
    Join-Path $InstallDir 'dalapp-host.exe'
}

function Invoke-HostAction {
    param(
        [Parameter(Mandatory)][string]$Exe,
        [Parameter(Mandatory)][string]$HostAction,
        [Parameter(Mandatory)][string]$Root,
        [int]$TimeoutMs = $ActionTimeoutMs
    )
    $psi = [System.Diagnostics.ProcessStartInfo]::new($Exe)
    $psi.ArgumentList.Add($HostAction)
    $psi.ArgumentList.Add($Root)
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true

    $proc = [System.Diagnostics.Process]::Start($psi)
    try {
        $proc.StandardInput.Close()
        # Drain stdout and stderr asynchronously BEFORE WaitForExit so a hung
        # child or full pipe buffer can never deadlock the timeout guard.
        $stdoutTask = $proc.StandardOutput.ReadToEndAsync()
        $stderrTask = $proc.StandardError.ReadToEndAsync()
        if (-not $proc.WaitForExit($TimeoutMs)) {
            try { $proc.Kill($true) } catch { try { $proc.Kill() } catch {} }
            try { [void]$proc.WaitForExit(2000) } catch {}
            try { [void]$stdoutTask.Wait(500) } catch {}
            try { [void]$stderrTask.Wait(500) } catch {}
            throw "dalapp-host $HostAction timed out after ${TimeoutMs}ms"
        }
        $stdout = if ($stdoutTask.Wait(2000)) { $stdoutTask.Result } else { '' }
        $stderr = if ($stderrTask.Wait(2000)) { $stderrTask.Result } else { '' }
        [pscustomobject]@{
            ExitCode = $proc.ExitCode
            Stdout   = $stdout.Trim()
            Stderr   = $stderr.Trim()
        }
    } finally {
        $proc.Dispose()
    }
}

function Test-HomeRunning {
    param([string]$Exe, [string]$Root)
    if (-not (Test-Path -LiteralPath $Exe -PathType Leaf)) { return $null }
    if (-not (Test-Path -LiteralPath $Root -PathType Container)) { return $null }
    $res = Invoke-HostAction -Exe $Exe -HostAction 'identify' -Root $Root
    if ($res.ExitCode -ne 0 -or [string]::IsNullOrWhiteSpace($res.Stdout)) { return $null }
    try {
        $parsed = $res.Stdout | ConvertFrom-Json -Depth 8
        if ($null -ne $parsed.ok -and $parsed.ok.home) {
            return $parsed.ok
        }
    } catch {}
    return $null
}

$exe = Resolve-InstalledExe

switch ($Action) {
    'Install' {
        if ([string]::IsNullOrWhiteSpace($SourceExe) -or -not (Test-Path -LiteralPath $SourceExe -PathType Leaf)) {
            throw 'Provide -SourceExe pointing to an existing verified dalapp-host.exe.'
        }
        $running = Test-HomeRunning -Exe $exe -Root $HomeRoot
        if ($null -ne $running) {
            throw "Refusing to overwrite while home $($running.home) is running. Run -Action Stop first."
        }
        New-Item -ItemType Directory -Path $InstallDir -Force | Out-Null
        $staged = "$exe.staging.$PID"
        Copy-Item -LiteralPath $SourceExe -Destination $staged -Force
        Move-Item -LiteralPath $staged -Destination $exe -Force

        if (-not (Test-Path -LiteralPath $HomeRoot -PathType Container)) {
            $initRes = Invoke-HostAction -Exe $exe -HostAction 'init' -Root $HomeRoot
            if ($initRes.ExitCode -ne 0) {
                throw "Failed to initialize home at $HomeRoot`: $($initRes.Stdout) $($initRes.Stderr)"
            }
        }

        if ($EnableAutostart) {
            $cmdLine = "`"$exe`" serve `"$HomeRoot`""
            New-ItemProperty -Path $RunKeyPath -Name $RunValueName -PropertyType String -Value $cmdLine -Force | Out-Null
        }

        [pscustomobject]@{
            InstalledExe = $exe
            HomeRoot     = $HomeRoot
            Autostart    = [bool]$EnableAutostart
        }
    }

    'Start' {
        if (-not (Test-Path -LiteralPath $exe -PathType Leaf)) {
            throw "Installed host not found at $exe. Run -Action Install first."
        }
        # Manual re-launch locates the already running single-writer home instead of starting a second writer.
        $existing = Test-HomeRunning -Exe $exe -Root $HomeRoot
        if ($null -ne $existing) {
            return [pscustomobject]@{
                Status   = 'already_running'
                Home     = $existing.home
                Protocol = $existing.protocol
                HomeRoot = $HomeRoot
            }
        }
        if (-not (Test-Path -LiteralPath $HomeRoot -PathType Container)) {
            throw "Home root does not exist at $HomeRoot. Run -Action Install first."
        }
        $psi = [System.Diagnostics.ProcessStartInfo]::new($exe)
        $psi.ArgumentList.Add('serve')
        $psi.ArgumentList.Add($HomeRoot)
        $psi.WorkingDirectory = $InstallDir
        $psi.UseShellExecute = $false
        $psi.CreateNoWindow = $true
        $started = [System.Diagnostics.Process]::Start($psi)

        $deadline = [DateTime]::UtcNow.AddSeconds(8)
        while ([DateTime]::UtcNow -lt $deadline) {
            $info = Test-HomeRunning -Exe $exe -Root $HomeRoot
            if ($null -ne $info) {
                return [pscustomobject]@{
                    Status   = 'started'
                    Pid      = $started.Id
                    Home     = $info.home
                    Protocol = $info.protocol
                    HomeRoot = $HomeRoot
                }
            }
            if ($started.HasExited) {
                throw "dalapp-host exited prematurely with code $($started.ExitCode)."
            }
            Start-Sleep -Milliseconds 50
        }
        try {
            if (-not $started.HasExited) { $started.Kill($true) }
        } catch {}
        throw 'Timed out waiting for dalapp-host pipe readiness.'
    }

    'Status' {
        $info = Test-HomeRunning -Exe $exe -Root $HomeRoot
        $autostart = $false
        try {
            $val = Get-ItemPropertyValue -Path $RunKeyPath -Name $RunValueName -ErrorAction Stop
            $autostart = -not [string]::IsNullOrWhiteSpace($val)
        } catch {}
        [pscustomobject]@{
            Installed = Test-Path -LiteralPath $exe -PathType Leaf
            Running   = $null -ne $info
            Home      = if ($null -ne $info) { $info.home } else { $null }
            Protocol  = if ($null -ne $info) { $info.protocol } else { $null }
            HomeRoot  = $HomeRoot
            Autostart = $autostart
        }
    }

    'Stop' {
        $info = Test-HomeRunning -Exe $exe -Root $HomeRoot
        if ($null -eq $info) {
            return [pscustomobject]@{ Status = 'not_running'; HomeRoot = $HomeRoot }
        }
        $res = Invoke-HostAction -Exe $exe -HostAction 'shutdown' -Root $HomeRoot
        if ($res.ExitCode -ne 0) {
            throw "Explicit shutdown failed: $($res.Stdout) $($res.Stderr)"
        }
        $deadline = [DateTime]::UtcNow.AddSeconds(8)
        while ([DateTime]::UtcNow -lt $deadline) {
            if ($null -eq (Test-HomeRunning -Exe $exe -Root $HomeRoot)) {
                return [pscustomobject]@{ Status = 'stopped'; Home = $info.home; HomeRoot = $HomeRoot }
            }
            Start-Sleep -Milliseconds 50
        }
        throw 'Host did not release its local endpoint within shutdown timeout.'
    }

    'Uninstall' {
        $info = Test-HomeRunning -Exe $exe -Root $HomeRoot
        if ($null -ne $info) {
            throw "Refusing to uninstall while home $($info.home) is running. Run -Action Stop first."
        }
        Remove-ItemProperty -Path $RunKeyPath -Name $RunValueName -ErrorAction SilentlyContinue
        if (Test-Path -LiteralPath $exe -PathType Leaf) {
            Remove-Item -LiteralPath $exe -Force
        }
        # Deliberately preserve $HomeRoot so owner data, history, and files remain intact!
        [pscustomobject]@{
            Status        = 'uninstalled'
            RemovedExe    = $exe
            PreservedHome = $HomeRoot
            HomeExists    = Test-Path -LiteralPath $HomeRoot -PathType Container
        }
    }
}
