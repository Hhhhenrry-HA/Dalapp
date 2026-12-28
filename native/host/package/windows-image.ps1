#requires -Version 7.1
[CmdletBinding()]
param(
    # Installed x64 MSVC Rust toolchain root (real cargo/rustc, not rustup proxies).
    [Parameter(Mandatory)][string]$RustToolchain,
    [Parameter(Mandatory)][string]$CargoCache,
    # Installed MSVC version root and Windows SDK root/version, not dev-shell state.
    [Parameter(Mandatory)][string]$Msvc,
    [Parameter(Mandatory)][string]$WindowsSdk,
    [Parameter(Mandatory)][ValidatePattern('^\d+\.\d+\.\d+\.\d+$')][string]$SdkVersion
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$target = 'x86_64-pc-windows-msvc'
$exeName = 'dalapp-host.exe'
$utf8 = [Text.UTF8Encoding]::new($false, $true)
$processes = [Collections.Generic.List[Diagnostics.Process]]::new()

function Require([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw $Message }
}

# Reject aliases/reparse ancestors before touching any generated directory.
function AbsoluteDirectory([string]$Path) {
    Require ([IO.Path]::IsPathFullyQualified($Path)) "Expected absolute directory: $Path"
    $item = Get-Item -LiteralPath ([IO.Path]::GetFullPath($Path)) -Force
    Require ($item -is [IO.DirectoryInfo]) "Not a directory: $Path"
    for ($part = $item; $null -ne $part; $part = $part.Parent) {
        Require (-not ($part.Attributes -band [IO.FileAttributes]::ReparsePoint)) "Reparse directory refused: $($part.FullName)"
    }
    $item.FullName
}

function NewChildDirectory([string]$Parent, [string]$Name) {
    $path = Join-Path $Parent $Name
    Require (-not (Test-Path -LiteralPath $path)) "Output already exists: $path"
    (New-Item -ItemType Directory -Path $path).FullName
}

function DrainPipe([IO.StreamReader]$Reader) {
    # Redirected Windows streams are synchronous. A resident's two reads last
    # until shutdown; they must not take the shared pool needed by stdin writes.
    [Threading.Tasks.Task[string]]::Factory.StartNew([Func[string]]$Reader.ReadToEnd,
        [Threading.CancellationToken]::None, [Threading.Tasks.TaskCreationOptions]::LongRunning,
        [Threading.Tasks.TaskScheduler]::Default)
}

function StartChild([string]$File, [string]$Directory, [hashtable]$Environment, [string[]]$Arguments, [byte[]]$InputBytes = $null) {
    $info = [Diagnostics.ProcessStartInfo]::new($File)
    $info.WorkingDirectory = $Directory
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardInput = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    $info.StandardOutputEncoding = $utf8
    # MSVC diagnostics use the host encoding; only stdout from the host is a protocol.
    $info.Environment.Clear()
    foreach ($entry in $Environment.GetEnumerator()) { $info.Environment[$entry.Key] = $entry.Value }
    foreach ($arg in $Arguments) { $info.ArgumentList.Add($arg) }
    $p = [Diagnostics.Process]::Start($info)
    $processes.Add($p)
    # The request protocol reads stdin to EOF before returning any reply.
    $stdin = $p.StandardInput.BaseStream
    if ($null -ne $InputBytes) {
        $write = $stdin.WriteAsync($InputBytes, 0, $InputBytes.Length)
        Require ($write.Wait(2000)) "$($Arguments[0]) stdin timed out"
    }
    $stdin.Dispose()
    @{ Process = $p; Out = DrainPipe $p.StandardOutput; Err = DrainPipe $p.StandardError }
}

function FinishChild([hashtable]$Child, [int]$Millis, [string]$Label) {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    $p = $Child.Process
    Require ($p.WaitForExit($Millis)) "$Label timed out"
    foreach ($task in $Child.Out, $Child.Err) {
        Require ($task.Wait([int][Math]::Max(0, $Millis - $timer.ElapsedMilliseconds))) "$Label output did not close"
    }
    $result = @{ Exit = $p.ExitCode; Out = $Child.Out.Result; Err = $Child.Err.Result }
    [void]$processes.Remove($p)
    $p.Dispose()
    $result
}

function RunTool([string]$File, [string]$Directory, [hashtable]$Environment, [string[]]$Arguments, [int]$Millis) {
    $child = StartChild $File $Directory $Environment $Arguments
    $name = [IO.Path]::GetFileName($File)
    $result = FinishChild $child $Millis $name
    Require ($result.Exit -eq 0) "$name failed ($($result.Exit))`n$($result.Out)`n$($result.Err)"
    $result.Out
}

function SystemEnvironment([string]$Profile, [string]$Temp) {
    @{
        SystemRoot = $windows; WINDIR = $windows; PATH = $system32
        TEMP = $Temp; TMP = $Temp; USERPROFILE = $Profile; HOME = $Profile
        LOCALAPPDATA = (Join-Path $Profile 'Local'); APPDATA = (Join-Path $Profile 'Roaming')
    }
}

function ReadReply([hashtable]$Child, [int]$Millis, [string]$Action) {
    $result = FinishChild $Child $Millis $Action
    $reply = ConvertFrom-Json -InputObject $result.Out -AsHashtable -NoEnumerate
    Require (($reply -is [Collections.IDictionary]) -and $reply.Count -eq 1 -and
        ($reply.Contains('ok') -xor $reply.Contains('error'))) "Invalid reply for $Action (exit $($result.Exit))"
    $result.Reply = $reply
    $result
}

function StartHost([string]$Action, [hashtable]$Intent) {
    $inputBytes = $null
    if ($null -ne $Intent) {
        $inputBytes = $utf8.GetBytes((ConvertTo-Json -InputObject @{
            protocol = $protocol; home = $homeId; intent = $Intent
        } -Compress -Depth 8))
    }
    StartChild $launchExe $launchImage $runtimeEnv @($Action, $homeRoot) $inputBytes
}

function CallHost([string]$Action, [hashtable]$Intent) {
    ReadReply (StartHost $Action $Intent) 10000 $Action
}

function ReplyOk([hashtable]$Result, [string]$Action) {
    Require ($Result.Exit -eq 0 -and $Result.Reply.Contains('ok')) "$Action failed ($($Result.Exit)): $($Result.Reply['error'])"
}

function Ready([hashtable]$Server) {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    do {
        if ($Server.Process.HasExited) {
            $early = ReadReply $Server 1000 'early serve exit'
            throw "Serve exited before readiness ($($early.Exit)): $($early.Reply['error'])"
        }
        $r = CallHost identify
        if ($r.Exit -eq 0) {
            Require ($r.Reply.Contains('ok') -and $r.Reply.ok.home -ceq $homeId -and
                $r.Reply.ok.protocol -eq $protocol) 'Unexpected named-pipe identity or protocol'
            return
        }
        Require ($r.Exit -eq 1 -and $r.Reply['error'] -ceq 'storage') 'Unexpected identify failure'
        Start-Sleep -Milliseconds 50
    } while ($timer.ElapsedMilliseconds -lt 15000)
    throw 'Named pipe did not become ready'
}

function StopHost([hashtable]$Server) {
    $r = CallHost shutdown
    ReplyOk $r shutdown
    Require ($null -eq $r.Reply.ok) 'Unexpected shutdown acknowledgement'
    $r = ReadReply $Server 10000 'serve exit'
    ReplyOk $r 'serve exit'
    Require ($null -eq $r.Reply.ok) 'Unexpected serve exit reply'
    $closed = CallHost identify
    Require ($closed.Exit -eq 1 -and $closed.Reply['error'] -ceq 'storage') 'Pipe still reachable after exit'
}

function RemoveOwnedRun([string]$ExpectedParent, [string]$Name, [string]$Path) {
    $expected = Join-Path (AbsoluteDirectory $ExpectedParent) $Name
    Require ($Name -cmatch '^w02-[a-f0-9]{32}$' -and $expected -ceq (AbsoluteDirectory $Path)) "Refusing recursive cleanup: $Path"
    for ($attempt = 0; $attempt -lt 20; $attempt++) {
        try { [IO.Directory]::Delete($expected, $true); return }
        catch [IO.IOException] { if ($attempt -eq 19) { throw }; Start-Sleep -Milliseconds 100 }
    }
}

Require ($IsWindows -and [Runtime.InteropServices.RuntimeInformation]::OSArchitecture -eq 'X64' -and
    [Runtime.InteropServices.RuntimeInformation]::ProcessArchitecture -eq 'X64') 'Requires native Windows x64 PowerShell 7'
$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
try {
    Require (-not ([Security.Principal.WindowsPrincipal]::new($identity).IsInRole(
        [Security.Principal.WindowsBuiltInRole]::Administrator))) 'Run as the current user without elevation'
} finally { $identity.Dispose() }
$windows = AbsoluteDirectory ([Environment]::GetFolderPath('Windows'))
$system32 = Join-Path $windows 'System32'
$native = AbsoluteDirectory (Join-Path $PSScriptRoot '..\..')
$targetParent = Join-Path $native 'target'
if (-not (Test-Path -LiteralPath $targetParent)) { [void](New-Item -ItemType Directory -Path $targetParent) }
$targetParent = AbsoluteDirectory $targetParent
$rust = AbsoluteDirectory $RustToolchain
$cache = AbsoluteDirectory $CargoCache
$vc = AbsoluteDirectory $Msvc
$sdk = AbsoluteDirectory $WindowsSdk
$tools = AbsoluteDirectory (Join-Path $vc 'bin\Hostx64\x64')
$cargo = Join-Path $rust 'bin\cargo.exe'
$rustc = Join-Path $rust 'bin\rustc.exe'
$dumpbin = Join-Path $tools 'dumpbin.exe'
foreach ($tool in $cargo, $rustc, $dumpbin, (Join-Path $tools 'link.exe'), (Join-Path $tools 'cl.exe'), (Join-Path $tools 'lib.exe')) {
    Require (Test-Path -LiteralPath $tool -PathType Leaf) "Missing preinstalled tool: $tool"
}
# Cargo also reads ancestor configs above its cwd. No inherited wrapper, target,
# source override, linker flags or credential configuration is allowed.
for ($p = [IO.DirectoryInfo]::new($targetParent); $null -ne $p; $p = $p.Parent) {
    foreach ($config in '.cargo\config', '.cargo\config.toml') {
        Require (-not (Test-Path -LiteralPath (Join-Path $p.FullName $config))) "Ambient Cargo config refused under $($p.FullName)"
    }
}

$nonce = [guid]::NewGuid().ToString('N')
$runName = "w02-$nonce"
$run = NewChildDirectory $targetParent $runName
$destination = Join-Path $targetParent "w02-image-$nonce"
try {
    $source = NewChildDirectory $run 'source'
    # Only explicit source inputs; never package the tree, caches, test homes or metadata.
    foreach ($file in 'Cargo.toml', 'Cargo.lock') { Copy-Item -LiteralPath (Join-Path $native $file) -Destination $source }
    foreach ($member in 'kernel', 'adapters', 'probe', 'embedded', 'resident', 'host', 'mobile') {
        $from = Join-Path $native $member
        $to = NewChildDirectory $source $member
        Copy-Item -LiteralPath (Join-Path $from 'Cargo.toml') -Destination $to
        Copy-Item -LiteralPath (Join-Path $from 'src') -Destination $to -Recurse
        $buildScript = Join-Path $from 'build.rs'
        if (Test-Path -LiteralPath $buildScript -PathType Leaf) { Copy-Item -LiteralPath $buildScript -Destination $to }
    }
    foreach ($inputTree in 'examples', 'fixtures', 'tests') {
        Copy-Item -LiteralPath (Join-Path $native "probe\$inputTree") -Destination (Join-Path $source 'probe') -Recurse
    }
    $lock = Join-Path $source 'Cargo.lock'
    $lockHash = (Get-FileHash -LiteralPath $lock).Hash
    $sourceLines = [string[]]@(Get-ChildItem -LiteralPath $source -Recurse -File | ForEach-Object {
        $rel = [IO.Path]::GetRelativePath($source, $_.FullName).Replace('\', '/')
        "$rel $((Get-FileHash -LiteralPath $_.FullName).Hash)"
    })
    [Array]::Sort($sourceLines, [StringComparer]::Ordinal)
    $sourceHash = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($utf8.GetBytes(($sourceLines -join "`n"))))

    $cargoHome = NewChildDirectory $run 'cargo-home'
    $registry = NewChildDirectory $cargoHome 'registry'
    foreach ($part in 'index', 'cache') {
        # Copy only crates.io sparse index and archives, not pre-unpacked sources/config/credentials.
        $inputDir = AbsoluteDirectory (Join-Path $cache "registry\$part\index.crates.io-1949cf8c6b5b557f")
        $destDir = NewChildDirectory $registry $part
        Copy-Item -LiteralPath $inputDir -Destination $destDir -Recurse
    }
    $out = NewChildDirectory $run 'release-build'
    $buildEnv = SystemEnvironment (NewChildDirectory $run 'build-profile') (NewChildDirectory $run 'build-temp')
    $buildEnv.PATH = "$tools;$(Join-Path $rust 'bin');$system32"
    $buildEnv.CARGO_HOME = $cargoHome
    $buildEnv.CARGO_NET_OFFLINE = 'true'
    $buildEnv.RUSTC = $rustc
    $buildEnv.CC_x86_64_pc_windows_msvc = Join-Path $tools 'cl.exe'
    $buildEnv.AR_x86_64_pc_windows_msvc = Join-Path $tools 'lib.exe'
    $buildEnv.CARGO_TARGET_X86_64_PC_WINDOWS_MSVC_LINKER = Join-Path $tools 'link.exe'
    $buildEnv.VSLANG = '1033'
    $buildEnv.INCLUDE = (@((Join-Path $vc 'include')) + @('ucrt', 'shared', 'um', 'winrt' | ForEach-Object {
        Join-Path $sdk "Include\$SdkVersion\$_"
    }) | ForEach-Object { AbsoluteDirectory $_ }) -join ';'
    $buildEnv.LIB = (@((Join-Path $vc 'lib\x64')) + @('ucrt', 'um' | ForEach-Object {
        Join-Path $sdk "Lib\$SdkVersion\$_\x64"
    }) | ForEach-Object { AbsoluteDirectory $_ }) -join ';'
    $flags = @('-C', 'target-feature=+crt-static', '-C', 'link-arg=/DEBUG:NONE', '-C', 'link-arg=/Brepro')
    foreach ($map in @(@($source, '/dalapp-source'), @($cargoHome, '/cargo-cache'), @($rust, '/rust-toolchain'), @($run, '/build'))) {
        $flags += "--remap-path-prefix=$($map[0])=$($map[1])"
    }
    $buildEnv.CARGO_ENCODED_RUSTFLAGS = $flags -join [char]31
    # cc also builds the bundled SQLite C source. MSVC applies this to __FILE__ as well as debug paths.
    $buildEnv.CL = "/pathmap:`"$run`"=/build"
    $version = RunTool $rustc $source $buildEnv @('-Vv') 10000
    Require ($version -match "(?m)^host: $target\r?$") "Expected rustc host $target"
    $cargoVersion = RunTool $cargo $source $buildEnv @('-V') 10000
    [void](RunTool $cargo $source $buildEnv @('build', '--frozen', '--offline', '--locked', '--release',
        '--target', $target, '--target-dir', $out, '--package', 'dalapp-host', '--bin', 'dalapp-host') 600000)
    Require ((Get-FileHash -LiteralPath $lock).Hash -ceq $lockHash) 'Cargo.lock changed during the build'
    $built = Join-Path $out "$target\release\$exeName"

    $pe = RunTool $dumpbin $source $buildEnv @('/headers', '/imports', $built) 15000
    Require ($pe -match '(?m)^\s*8664 machine \(x64\)\s*$') 'Not an x64 Windows PE'
    $imports = @([regex]::Matches($pe, '(?im)^\s+([a-z0-9_.-]+\.dll)\s*$') | ForEach-Object { $_.Groups[1].Value.ToUpperInvariant() } | Sort-Object -Unique)
    # Platform imports only; no developer DLL, redistributable CRT or bundled runtime.
    $platformDlls = @('ADVAPI32.DLL', 'BCRYPT.DLL', 'BCRYPTPRIMITIVES.DLL', 'CRYPT32.DLL', 'KERNEL32.DLL', 'NTDLL.DLL', 'USERENV.DLL', 'WS2_32.DLL')
    Require ($imports -contains 'KERNEL32.DLL' -and $imports -contains 'CRYPT32.DLL') 'Expected host Windows imports missing'
    foreach ($dll in $imports) {
        Require ($dll -cin $platformDlls -or $dll -cmatch '^API-MS-WIN-CORE-[A-Z0-9-]+\.DLL$') "Unexpected PE dependency: $dll (imports: $($imports -join ', '))"
    }
    # /Brepro may add a reproducibility marker, but no CodeView/PDB records.
    Require ($pe -notmatch '(?im)\b(RSDS|NB10|CodeView)\b|\.pdb\b') 'CodeView or PDB reference in PE'
    $bin = [IO.File]::ReadAllBytes($built)
    $binaryText = @([Text.Encoding]::UTF8.GetString($bin),
        [Text.Encoding]::Unicode.GetString($bin), [Text.Encoding]::Unicode.GetString($bin, 1, $bin.Length - 1))
    foreach ($view in $binaryText) {
        $pathHit = [regex]::Match($view, '(?i)(?<![a-z0-9])[a-z]:[\\/][\\/]*(?:[a-z0-9 _.$~-]+[\\/])+[a-z0-9 _.$~-]+')
        Require (-not $pathHit.Success) "Absolute build-machine path in PE: $($pathHit.Value)"
        foreach ($localRoot in $native, $rust, $cache, $vc, $sdk, $windows) {
            foreach ($spelling in $localRoot, $localRoot.Replace('\', '/')) {
                Require (-not $view.Contains($spelling, [StringComparison]::OrdinalIgnoreCase)) 'Known local root in PE'
            }
        }
    }
    $imageHash = (Get-FileHash -LiteralPath $built).Hash

    $temp = NewChildDirectory $run '普通用户 临时验证'
    $launchImage = NewChildDirectory $temp '独立 镜像'
    $runtimeEnv = SystemEnvironment (NewChildDirectory $temp '用户') (NewChildDirectory $temp '临时')
    $homeRoot = Join-Path $temp '私有 家'
    $launchExe = Join-Path $launchImage $exeName
    Copy-Item -LiteralPath $built -Destination $launchExe
    Require ((Get-FileHash -LiteralPath $launchExe).Hash -ceq $imageHash) 'Image copy differs from built EXE'

    Require (-not (Test-Path -LiteralPath $homeRoot)) 'Self-test home already exists'
    $r = CallHost init
    ReplyOk $r init
    $homeId = $r.Reply.ok.home
    $protocol = $r.Reply.ok.protocol
    Require ($homeId -cmatch '^[a-f0-9]{32}$' -and $protocol -gt 0) 'Invalid initial home identity/protocol'
    $server = StartHost serve
    Ready $server
    foreach ($action in 'serve', 'export') {
        $blocked = CallHost $action
        Require ($blocked.Exit -eq 1 -and $blocked.Reply['error'] -ceq 'locked') "Concurrent $action did not hit the writer lock"
    }
    Require (-not $server.Process.HasExited) 'Original writer did not survive competing commands'
    $list = @{ action = 'contacts'; limit = 2 }
    $r = CallHost request $list
    ReplyOk $r 'initial contacts'
    Require ($r.Reply.ok -is [array] -and $r.Reply.ok.Count -eq 0) 'Fresh home is not empty'
    $name = '离线验证联系人'
    $r = CallHost request @{ action = 'create'; name = $name }
    ReplyOk $r 'create contact'
    $assistant = $r.Reply.ok.assistant
    Require ($r.Reply.ok.home -ceq $homeId -and $assistant -cmatch '^[a-f0-9]{32}$') 'Invalid created contact identity'
    $original = $r.Reply.ok
    $r = CallHost request @{ action = 'project'; target = $original; name = '独立 项目' }
    ReplyOk $r 'create private project'
    $project = $r.Reply.ok.id
    $filename = '工作纪要.txt'
    $data = $utf8.GetBytes('只保留已确认的这一份。')
    $digest = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($data)).ToLowerInvariant()
    $r = CallHost request @{ action = 'prepare_import'; target = $original; project = $project; name = $filename }
    ReplyOk $r 'prepare import'
    $upload = @{ action = 'new_upload'; choice = $r.Reply.ok; bytes = [int[]]$data }
    $r = CallHost request $upload
    ReplyOk $r 'save project file'
    $fileVersion = $r.Reply.ok.id
    Require ($r.Reply.ok.digest -ceq $digest -and $r.Reply.ok.revision -eq 1) 'Unexpected saved file'
    $upload.bytes = @(0,1,2)
    $stale = CallHost request $upload
    Require ($stale.Reply['error'] -ceq 'stale') 'A used destination overwrote the file'
    StopHost $server

    $server = StartHost serve
    Ready $server
    $r = CallHost request $list
    ReplyOk $r 'reopened contacts'
    Require ($r.Reply.ok -is [array] -and $r.Reply.ok.Count -eq 1) 'Reopened home does not have exactly one contact'
    $contact = $r.Reply.ok[0]
    Require ($contact.target.home -ceq $homeId -and $contact.target.assistant -ceq $assistant -and
        $contact.name -ceq $name -and $null -eq $contact.last_private) 'Original contact was not retained'
    $r = CallHost request @{ action = 'project_files'; target = $original; project = $project; query = '纪要' }
    ReplyOk $r 'reopened project'
    $files = $r.Reply.ok.files
    Require ($r.Reply.ok.writable -and $files.Count -eq 1 -and $files[0].id -ceq $fileVersion -and
        $files[0].path -ceq $filename -and $files[0].digest -ceq $digest -and $files[0].revision -eq 1) 'Project copy changed on reopen'
    StopHost $server

    $r = CallHost export
    ReplyOk $r export
    Require ($r.Reply.ok.directory -cmatch '^export-[a-f0-9]{32}$') 'Unexpected readable-export directory'
    $exportDir = AbsoluteDirectory (Join-Path $homeRoot $r.Reply.ok.directory)
    $manifest = ConvertFrom-Json -AsHashtable ([IO.File]::ReadAllText((Join-Path $exportDir 'manifest.json'), $utf8))
    Require ($manifest.kind -ceq 'readable' -and $manifest.source_home -ceq $homeId -and
        $null -eq $manifest.read_only_identity -and $manifest.encrypted -eq $false -and
        $manifest.missing.Count -eq 0) 'Invalid readable-export manifest'
    $rows = $manifest.records.tables.assistants
    Require ($rows.Count -eq 1 -and $rows[0].id -ceq $assistant -and $rows[0].name -ceq $name) 'Export omitted the original contact'
    foreach ($grant in $manifest.records.tables.grants) {
        Require (-not $grant.Contains('verifier')) 'Readable export contains a credential verifier'
    }
    $payload = "resource-$digest.bin"
    Require ($manifest.files.Count -eq 3 -and $manifest.files.Contains('history.txt') -and
        $manifest.files.Contains('FORMAT.txt') -and $manifest.files.Contains($payload) -and
        $manifest.files[$payload].sha256 -ceq $digest) 'Export did not preserve the exact confirmed bytes'
    $exportFiles = @(Get-ChildItem -LiteralPath $exportDir -Force)
    Require ($exportFiles.Count -eq ($manifest.files.Count + 1)) 'Unexpected files in readable export'
    foreach ($file in $exportFiles) {
        Require (-not $file.PSIsContainer -and -not ($file.Attributes -band [IO.FileAttributes]::ReparsePoint)) 'Unexpected export directory or reparse point'
        if ($file.Name -ceq 'manifest.json') { continue }
        $stamp = $manifest.files[$file.Name]
        Require ($null -ne $stamp -and $stamp.bytes -eq $file.Length -and
            $stamp.sha256 -eq (Get-FileHash -LiteralPath $file.FullName).Hash) 'Readable export file differs from manifest'
    }
    $history = [IO.File]::ReadAllText((Join-Path $exportDir 'history.txt'), $utf8)
    Require ($history.Contains($name) -and $history.Contains($assistant)) 'Readable history omitted the contact'

    # Publish only the exact, tested, one-file image after all checks. No session data moves with it.
    Require (@(Get-ChildItem -LiteralPath $launchImage -Force).Count -eq 1 -and
        (Get-FileHash -LiteralPath $launchExe).Hash -ceq $imageHash) 'Tested image contents changed'
    Require ((AbsoluteDirectory $launchImage) -ceq (Join-Path $temp '独立 镜像') -and
        [IO.Path]::GetDirectoryName($destination) -ceq $targetParent -and
        -not (Test-Path -LiteralPath $destination)) 'Unsafe image publication path'
    [IO.Directory]::Move($launchImage, $destination)
    $receipt = [ordered]@{
        result = 'PASS: offline build, ordinary-user image smoke; not installation or W02 completion'
        image = $destination; target = $target; protocol = $protocol
        rustc = ($version -split '\r?\n')[0]; cargo = $cargoVersion.Trim()
        lock_sha256 = $lockHash; source_sha256 = $sourceHash; exe_sha256 = $imageHash; imports = $imports
        checks = @('fresh Chinese root and empty contacts', 'real named-pipe identify', 'duplicate serve and live export locked',
            'create contact and reopen exact identity/contact', 'two shutdown acknowledgements and zero exits; pipe closed',
            'project import; stale overwrite refused; reopen exact version and digest',
            'offline readable export with matching contact and file digests')
    }
} finally {
    $cleanupErrors = @()
    foreach ($p in $processes) {
        try {
            if (-not $p.HasExited) { $p.Kill($true) }
            Require ($p.WaitForExit(5000)) 'Owned process did not exit during cleanup'
        } catch { $cleanupErrors += $_ } finally { $p.Dispose() }
    }
    if ($cleanupErrors.Count -gt 0) { throw "Process cleanup failed; isolated directory retained: $run`n$cleanupErrors" }
    RemoveOwnedRun $targetParent $runName $run
}
$receipt | ConvertTo-Json -Depth 4
