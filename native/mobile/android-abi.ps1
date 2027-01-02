# Shared by the per-architecture workers and the final APK inspection.
function Assert-AndroidElf($headers, $target, [string]$label) {
    $machine = [regex]::Escape($target.Machine)
    if (!($headers -match "Machine:\s+$machine\s*$") -or !($headers -match "Class:\s+ELF64\s*$")) {
        throw "Unexpected ELF architecture: $label"
    }
    $segments = @($headers -match '^\s*LOAD\s')
    if (!$segments -or ($segments -notmatch '\s0x4000\s*$')) { throw "ELF alignment: $label" }
}

function Build-AndroidLibrary($triple, $bin, $Cargo, $manifest) {
    $prefix = $triple.Replace('-', '_')
    $cc = (Resolve-Path -LiteralPath (Join-Path $bin "${triple}26-clang.cmd")).Path
    Set-Item "env:CC_$prefix" $cc
    Set-Item "env:AR_$prefix" (Join-Path $bin 'llvm-ar.exe')
    Set-Item "env:CARGO_TARGET_$($prefix.ToUpperInvariant())_LINKER" $cc
    Set-Item "env:CARGO_TARGET_$($prefix.ToUpperInvariant())_RUSTFLAGS" '-C link-arg=-Wl,-z,max-page-size=16384'
    & $Cargo build --manifest-path $manifest --offline --locked --release --target $triple -p dalapp-mobile
}

function Assert-AndroidLibrary($triple, $bin, $target) {
    $expectedSymbols = 'start','startWith','browser','networkSettings','previewTool','toolSettings','editService','retireService','configureResource','removeResource','discoverModels','configureService','removeService','startBound','provisionService','importDocument','workspaceDocument','exchange','issueForwarder','forward','destroyForwarder','close','wake','readable','sample'
    $expectedSymbols += 'speech','portraits','documentPreview','releaseInfo','taskEditor','providerEdit'
    $lib = Get-Item -LiteralPath (Join-Path $env:CARGO_TARGET_DIR "$triple/release/libdalapp_mobile.so")
    $elf = & (Join-Path $bin 'llvm-readelf.exe') --file-header --program-headers --dynamic --dyn-syms --wide $lib.FullName
    Assert-AndroidElf $elf $target $triple
    $jni = @($elf -match 'Java_com_henry_dalapp_mobile_NativeBinding_')
    if ($jni.Count -ne $expectedSymbols.Count) { throw "Unexpected JNI export count: $triple" }
    foreach ($symbol in $expectedSymbols) {
        if (!($jni -match "Java_com_henry_dalapp_mobile_NativeBinding_${symbol}$")) { throw "Missing JNI export: $symbol" }
    }
    "$triple : $($lib.Length) bytes"
    $elf | Select-String 'Machine:|NEEDED| LOAD |Java_com_henry_dalapp_mobile_NativeBinding_'
}
