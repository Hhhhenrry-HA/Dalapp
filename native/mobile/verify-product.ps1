# Only the hosted jobs prepare dependencies. Normal android.ps1 runs stay offline.
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
if ($env:GITHUB_ACTIONS -ne 'true' -or $env:RUNNER_ENVIRONMENT -ne 'github-hosted' -or
    ($env:GITHUB_EVENT_NAME -ne 'workflow_dispatch' -and
        !($env:GITHUB_EVENT_NAME -eq 'push' -and $env:GITHUB_REF -eq 'refs/heads/main')) -or !$env:RUNNER_TEMP) {
    throw 'Use the Android candidate job in Verify Dalapp.'
}
$platform = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot '../../gradle/android-targets.json') | ConvertFrom-Json -AsHashtable
$sdkManager = Join-Path $env:ANDROID_HOME 'cmdline-tools/latest/bin/sdkmanager.bat'
1..30 | ForEach-Object { 'y' } | & $sdkManager --licenses | Out-Null
& $sdkManager --install "platforms;$($platform.Platform)" "build-tools;$($platform.BuildTools)" "ndk;$($platform.Ndk)"
foreach ($triple in $platform.Targets.Keys) {
    $source = @(Get-ChildItem -Path (Join-Path $env:RUNNER_TEMP "dalapp-abis/android-rust-$triple-*/libdalapp_mobile.so") -File)
    if ($source.Count -ne 1) { throw "Expected one Android library for $triple" }
    $dest = Join-Path $PSScriptRoot "target/$triple/release"
    New-Item -ItemType Directory -Path $dest | Out-Null
    Copy-Item -LiteralPath $source[0].FullName -Destination $dest
}

# Recreate just the upstream CLI inputs. The same proxy-input.ps1 checks
# every uncompressed binary and notice against its pin before Gradle runs.
function Write-ProxyEntry($archive, [string]$name, [IO.Stream]$source) {
    try {
        $stream = $archive.CreateEntry($name, [IO.Compression.CompressionLevel]::NoCompression).Open()
        try {
            $buffer = [byte[]]::new(65536)
            $size = 0
            while (($count = $source.Read($buffer, 0, $buffer.Length)) -gt 0) {
                $size += $count
                if ($size -gt 64MB) { throw "Oversized proxy component: $name" }
                $stream.Write($buffer, 0, $count)
            }
        } finally { $stream.Dispose() }
    } finally { $source.Dispose() }
}

$tag = $platform.ProxyVersion
$archivePath = Join-Path $env:RUNNER_TEMP 'dalapp-network-input.zip'
$http = [Net.Http.HttpClient]::new()
$archive = [IO.Compression.ZipFile]::Open($archivePath, 'Create')
try {
    foreach ($target in $platform.Targets.Values) {
        $url = "https://github.com/MetaCubeX/mihomo/releases/download/$tag/mihomo-android-$($target.Proxy)-$tag.gz"
        $body = $http.GetStreamAsync($url).GetAwaiter().GetResult()
        $binary = [IO.Compression.GZipStream]::new($body, [IO.Compression.CompressionMode]::Decompress)
        Write-ProxyEntry $archive "lib/$($target.Abi)/libmihomo.so" $binary
    }
    $license = $http.GetStreamAsync("https://raw.githubusercontent.com/MetaCubeX/mihomo/$tag/LICENSE").GetAwaiter().GetResult()
    Write-ProxyEntry $archive 'assets/mihomo/LICENSE.txt' $license
    $source = "Mihomo $tag · MetaCubeX · GPL-3.0`nhttps://github.com/MetaCubeX/mihomo/tree/$tag`n"
    Write-ProxyEntry $archive 'assets/mihomo/SOURCE.txt' ([IO.MemoryStream]::new([Text.Encoding]::UTF8.GetBytes($source)))
} finally {
    $archive.Dispose()
    $http.Dispose()
}

$linuxInputs = @{}
if ($env:DALAPP_VERIFY_TARGET -in 'vps-candidate','joint-candidate') {
    $pair = Join-Path $env:RUNNER_TEMP 'dalapp-linux'
    $linuxInputs.LinuxApkRoot = Join-Path $pair 'apk'
    $linuxInputs.LinuxManifestSha256 = $env:DALAPP_LINUX_MANIFEST
    & python -I -B (Join-Path $PSScriptRoot '../distribution/release.py') verify-assets $linuxInputs.LinuxApkRoot $linuxInputs.LinuxManifestSha256 --evidence (Join-Path $pair 'evidence')
}
& (Join-Path $PSScriptRoot 'android.ps1') -Product -Cloud -Tests -WithNetwork -ProxyArchive $archivePath @linuxInputs

# A packaged APK by itself cannot stand in for the two dependency graphs
# or for the original-screen journeys using this checkout's JNI.
$build = Join-Path $PSScriptRoot 'target/product'
foreach ($report in 'releaseCompileClasspath', 'releaseRuntimeClasspath') {
    if (!(Get-Item -LiteralPath (Join-Path $build "graphs/$report.txt")).Length) { throw "Missing $report" }
}
$reports = Get-ChildItem -LiteralPath (Join-Path $build 'app/test-results/testReleaseUnitTest') -Filter 'TEST-*.xml'
if (!$reports) { throw 'Missing Android candidate test reports' }
foreach ($report in $reports) {
    $suite = ([xml](Get-Content -Raw -Encoding utf8 -LiteralPath $report.FullName)).testsuite
    if (!$suite -or [int]$suite.tests -eq 0 -or [int]$suite.skipped -or [int]$suite.failures -or [int]$suite.errors) {
        throw "Incomplete Android candidate journey: $($report.Name)"
    }
}

if ($env:DALAPP_VERIFY_TARGET -eq 'joint-candidate') {
    $sample = Get-Content -Raw -LiteralPath (Join-Path $env:DALAPP_INTEROP 'sample.json') | ConvertFrom-Json
    $result = Get-Content -Raw -LiteralPath (Join-Path $env:DALAPP_INTEROP 'mobile.json') | ConvertFrom-Json -AsHashtable
    $frontends = @(Get-ChildItem -LiteralPath (Join-Path $pair 'evidence') -Filter 'service-*.json' | ForEach-Object {
        (Get-Content -Raw -LiteralPath $_.FullName | ConvertFrom-Json).frontend
    })
    if ($frontends.Count -ne 2 -or ($frontends -cne $sample.frontend) -or
        $result.archive_sha256 -cne $sample.receipt.archive_sha256 -or !$result.home) {
        throw 'Different Linux and Android recovery fixtures'
    }
    $result.frontend = $sample.frontend
    $image = if ($env:DALAPP_VERSION) { 'upgrade' } else { 'product' }
    $apks = @(Get-ChildItem -Path (Join-Path $PSScriptRoot "target/android-package/*/dalapp-$image-unsigned-aligned.apk") -File)
    if ($apks.Count -ne 1) { throw "Expected one inspected $image APK" }
    $digest = (Get-FileHash -LiteralPath $apks[0].FullName).Hash.ToLowerInvariant()
    if ($env:DALAPP_VERSION) { $result.upgrade_apk = $digest }
    else { $result.apk = @{ bytes = $apks[0].Length; sha256 = $digest } }
    "report=$($result | ConvertTo-Json -Compress -Depth 3)" | Out-File -Encoding utf8 -Append $env:GITHUB_OUTPUT
}
