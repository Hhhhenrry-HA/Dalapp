param([Parameter(Mandatory)][string]$Triple, [switch]$Reuse)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
if ($env:GITHUB_ACTIONS -ne 'true' -or $env:RUNNER_ENVIRONMENT -ne 'github-hosted') {
    throw 'Use the hosted Android native job.'
}
$platform = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot '../../gradle/android-targets.json') | ConvertFrom-Json -AsHashtable
if ($Triple -cnotin $platform.Targets.Keys) { throw "Unknown Android target: $Triple" }
. (Join-Path $PSScriptRoot 'android-abi.ps1')
$sdkManager = Join-Path $env:ANDROID_HOME 'cmdline-tools/latest/bin/sdkmanager.bat'
1..30 | ForEach-Object { 'y' } | & $sdkManager --licenses | Out-Null
& $sdkManager --install "ndk;$($platform.Ndk)"
$bin = Join-Path $env:ANDROID_HOME "ndk/$($platform.Ndk)/toolchains/llvm/prebuilt/windows-x86_64/bin"
$env:CARGO_TARGET_DIR = Join-Path $PSScriptRoot 'target'
if (!$Reuse) {
    $manifest = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../Cargo.toml')).Path
    & rustup target add $Triple
    & cargo fetch --manifest-path $manifest --locked
    Build-AndroidLibrary $Triple $bin (Get-Command cargo.exe).Source $manifest
}
Assert-AndroidLibrary $Triple $bin $platform.Targets[$Triple]
