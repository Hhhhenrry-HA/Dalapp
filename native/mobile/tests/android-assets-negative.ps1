# Host-only negative packaging checks. No valid ELF or Android artifact is created.
param([string]$Python = 'python')
$ErrorActionPreference = 'Stop'
$build = Join-Path $PSScriptRoot '../android.ps1'
$mobile = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$test = Join-Path $mobile "target/distribution-negative-$([guid]::NewGuid().ToString('N'))"
$apk = Join-Path $test 'apk'
$payload = Join-Path $apk 'assets/dalapp-host-linux'
$negativeNdk = Join-Path $test 'not-an-ndk'
New-Item -ItemType Directory -Path $payload | Out-Null

function Reject([hashtable]$arguments, [string]$code) {
    $messages = [Collections.Generic.List[string]]::new()
    $failed = $false
    try {
        # Even a regression in the initial guard cannot progress to Android construction.
        & $build -Python $Python -Ndk $negativeNdk @arguments *>&1 | ForEach-Object { $messages.Add($_.ToString()) }
    } catch {
        $failed = $true
        $messages.Add($_.ToString())
        $messages.Add($_.FullyQualifiedErrorId)
    }
    if (!$failed -or !($messages -match $code)) { throw "Expected rejection $code; got: $($messages -join '; ')" }
}

try {
    $targets = [ordered]@{}
    foreach ($arch in 'amd64','arm64') {
        $name = "dalapp-host-linux-$arch"
        $path = Join-Path $payload $name
        [IO.File]::WriteAllBytes($path, [Text.Encoding]::ASCII.GetBytes("not ELF $arch"))
        $targets[$arch] = [ordered]@{
            file = $name; sha256 = (Get-FileHash -LiteralPath $path).Hash.ToLowerInvariant()
            size = (Get-Item -LiteralPath $path).Length
        }
    }
    $doc = [ordered]@{ os = 'linux'; program = 'dalapp-host'; schema = 1; targets = $targets }
    $manifest = Join-Path $payload 'manifest.json'
    [IO.File]::WriteAllText($manifest, (($doc | ConvertTo-Json -Compress -Depth 6) + "`n"), [Text.Encoding]::ASCII)
    $pin = (Get-FileHash -LiteralPath $manifest).Hash.ToLowerInvariant()
    Reject @{ LinuxApkRoot = $apk } '^LINUX_ASSET_PARAMETER_PAIR'
    Reject @{ LinuxManifestSha256 = $pin } '^LINUX_ASSET_PARAMETER_PAIR'
    Reject @{ LinuxApkRoot = $apk; LinuxManifestSha256 = ('0' * 64) } 'MANIFEST_PIN'
    Reject @{ LinuxApkRoot = $apk; LinuxManifestSha256 = $pin } 'ELF_HEADER'
    [IO.File]::WriteAllText((Join-Path $payload 'extra'), 'unexpected')
    Reject @{ LinuxApkRoot = $apk; LinuxManifestSha256 = $pin } 'APK_LAYOUT'
    'Linux APK negative probe passed: paired options, wrong pin, pinned non-ELF, extra file all refused before Android build'
} finally {
    $resolved = (Resolve-Path -LiteralPath $test).Path
    if ($resolved -cne [IO.Path]::GetFullPath($test) -or [IO.Path]::GetDirectoryName($resolved) -cne (Join-Path $mobile 'target')) {
        throw 'Refusing to clean an unexpected directory'
    }
    Remove-Item -LiteralPath $resolved -Recurse -Force
}
