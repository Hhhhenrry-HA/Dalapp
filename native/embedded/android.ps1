# Run in a fresh pwsh process. Neither installs an APK nor starts an emulator.
param([Parameter(Mandatory)][string]$Ndk)
$ErrorActionPreference = 'Stop'
$bin = (Resolve-Path -LiteralPath (Join-Path $Ndk 'toolchains/llvm/prebuilt/windows-x86_64/bin')).Path
$manifest = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../Cargo.toml')).Path
$env:CARGO_TARGET_DIR = Join-Path (Split-Path $manifest) 'target'
foreach ($triple in 'aarch64-linux-android', 'x86_64-linux-android') {
    $prefix = $triple.Replace('-', '_')
    $key = $prefix.ToUpperInvariant()
    $cc = (Resolve-Path -LiteralPath (Join-Path $bin "${triple}26-clang.cmd")).Path
    Set-Item "env:CC_$prefix" $cc
    Set-Item "env:AR_$prefix" (Join-Path $bin 'llvm-ar.exe')
    Set-Item "env:CARGO_TARGET_${key}_LINKER" $cc
    Set-Item "env:CARGO_TARGET_${key}_RUSTFLAGS" '-C link-arg=-Wl,-z,max-page-size=16384'
    cargo build --manifest-path $manifest --offline --locked --release --target $triple -p dalapp-embedded-probe
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    $lib = Get-Item -LiteralPath (Join-Path $env:CARGO_TARGET_DIR "$triple/release/libdalapp_embedded_probe.so")
    "$triple : $($lib.Length) bytes"
    & (Join-Path $bin 'llvm-readelf.exe') --file-header --program-headers --dynamic --dyn-syms --wide $lib.FullName |
        Select-String 'Machine:|NEEDED| LOAD |Java_dalapp_probe_NativeProbe_'
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
