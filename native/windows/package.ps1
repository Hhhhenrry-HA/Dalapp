#requires -Version 7.2
# Cloud packaging only. No registration, installation or launch on the builder.
[CmdletBinding()]
param(
    [ValidatePattern('^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$')]
    [string] $Version = '0.0.0',
    [string] $Cargo = 'cargo',
    [string] $Wix = 'wix'
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
if (!$IsWindows) { throw 'Windows x64 required' }
$target = 'x86_64-pc-windows-msvc'
$native = Split-Path $PSScriptRoot
$dir = (New-Item -ItemType Directory -Path (Join-Path $PSScriptRoot 'build') -Force).FullName
$manifest = Join-Path $native 'Cargo.toml'
$shellManifest = Join-Path $PSScriptRoot 'shell/Cargo.toml'
$product = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'shell/tauri.conf.json') -Raw | ConvertFrom-Json
$upgrade = $product.bundle.windows.wix.upgradeCode
if ($Version -ne '0.0.0') {
    # The new desktop replaces the installed product, not an isolated preview.
    $legacy = Join-Path (Split-Path $native) 'server/windows/Dalapp.wxs'
    $upgrade = ([xml](Get-Content -LiteralPath $legacy -Raw)).Wix.Package.UpgradeCode
    if (![Guid]::Parse($upgrade)) { throw 'Missing prior installer family' }
}
$bootstrap = Join-Path $dir 'MicrosoftEdgeWebview2Setup.exe'
Invoke-WebRequest -Uri 'https://go.microsoft.com/fwlink/p/?LinkId=2124703' -OutFile $bootstrap
$publisher = Get-AuthenticodeSignature -LiteralPath $bootstrap
if ($publisher.Status -ne 'Valid' -or $publisher.SignerCertificate.Subject -notmatch '(^|, )O=Microsoft Corporation(,|$)') {
    throw 'Unexpected WebView2 installer signature'
}

# One rabbit image for the EXE, tray, Start menu and Programs and Features.
Add-Type -AssemblyName System.Drawing
$icon = [Drawing.Image]::FromFile((Join-Path (Split-Path $native) 'docs/icon.png'))
$images = [Collections.Generic.List[byte[]]]::new()
$sizes = 16,24,32,48,64,128,256
try {
    foreach ($size in $sizes) {
        $bitmap = [Drawing.Bitmap]::new($icon, $size, $size)
        $data = [IO.MemoryStream]::new()
        try {
            $bitmap.Save($data, [Drawing.Imaging.ImageFormat]::Png)
            $images.Add($data.ToArray())
        } finally {
            $data.Dispose()
            $bitmap.Dispose()
        }
    }
} finally { $icon.Dispose() }
$writer = [IO.BinaryWriter]::new([IO.File]::Create((Join-Path $dir 'Dalapp.ico')))
try {
    $writer.Write([uint16]0)
    $writer.Write([uint16]1)
    $writer.Write([uint16]$sizes.Count)
    $offset = 6 + 16 * $sizes.Count
    for ($i = 0; $i -lt $sizes.Count; $i++) {
        $side = [byte]($sizes[$i] % 256)
        $writer.Write($side)
        $writer.Write($side)
        $writer.Write([uint16]0)
        $writer.Write([uint16]1)
        $writer.Write([uint16]32)
        $writer.Write([uint32]$images[$i].Length)
        $writer.Write([uint32]$offset)
        $offset += $images[$i].Length
    }
    foreach ($png in $images) { $writer.Write([byte[]]$png) }
} finally { $writer.Dispose() }

foreach ($file in $manifest,$shellManifest) {
    & $Cargo fetch --manifest-path $file --locked --target $target
}
$build = @('build','--locked','--offline','--release','--target',$target,'--target-dir',(Join-Path $dir 'target'))
& $Cargo @build --manifest-path $manifest -p dalapp-host --bin dalapp-host
$previous = $env:TAURI_CONFIG
try {
    $env:TAURI_CONFIG = @{ version = $Version; bundle = @{ windows = @{ wix = @{ upgradeCode = $upgrade } } } } |
        ConvertTo-Json -Depth 5 -Compress
    & $Cargo @build --manifest-path $shellManifest --bin dalapp
} finally { $env:TAURI_CONFIG = $previous }
foreach ($exe in 'dalapp.exe','dalapp-host.exe') {
    Copy-Item -LiteralPath (Join-Path $dir "target/$target/release/$exe") -Destination $dir -Force
}
$output = Join-Path $dir "dalapp-v$Version-windows-x64.msi"
$definitions = @('-d',"Version=$Version",'-d',"Upgrade=$upgrade",'-d',"AppId=$($product.identifier)",'-d',"Dir=$dir")
& $Wix build -arch x64 @definitions -pdbtype none (Join-Path $PSScriptRoot 'Desktop.wxs') -o $output
Get-FileHash -LiteralPath $output -Algorithm SHA256
