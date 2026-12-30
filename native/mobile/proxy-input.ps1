# Read only the official, unmodified v1.19.27 CLI and notices from a local ZIP.
# The input can also be a released APK. No DEX, manifest or application data is used.
function Copy-ProxyInput([string]$archive, [string]$work, $targets) {
    $pins = @{
        'lib/arm64-v8a/libmihomo.so' = 'aa6acb8d8e0233be10ac221afd9bbbfa238b8775c7440eb843ac0d77bd600477'
        'lib/armeabi-v7a/libmihomo.so' = '54265985a1aabc8da7de97dd5471c7a9c855594eaed53f92a3d0b5bd0147ef15'
        'lib/x86_64/libmihomo.so' = '92bd7338869038da49a13d0f3c417c6cf8e7194b5f3c6ccf02f80bcf3d5d424e'
        'lib/x86/libmihomo.so' = '69ca46bb4ddd44f45f22322ed1b4c221b804473dd5692810cc9214f9471be8f3'
        'assets/mihomo/LICENSE.txt' = '3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986'
        'assets/mihomo/SOURCE.txt' = 'ad1aad51d741b3da163b39871041331d6741df8c9d23ba9b3a2a5ae60700a522'
    }
    $zip = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $archive).Path)
    try {
        $names = @('assets/mihomo/LICENSE.txt','assets/mihomo/SOURCE.txt')
        foreach ($target in $targets.Values) { $names += "lib/$($target.Abi)/libmihomo.so" }
        foreach ($name in $names) {
            $entry = $zip.GetEntry($name)
            if (!$entry -or $entry.Length -gt 64MB -or !$pins[$name]) { throw "Missing or invalid proxy component: $name" }
            $path = Join-Path $work $name
            [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($path)) | Out-Null
            $inputStream = $entry.Open()
            try {
                $outputStream = [IO.File]::Open($path, 'CreateNew', 'Write', 'None')
                try { Assert-AssetBytes $inputStream $entry.Length $pins[$name] $outputStream }
                finally { $outputStream.Dispose() }
            } finally { $inputStream.Dispose() }
            [pscustomobject]@{ Name = $name; Size = $entry.Length; Sha256 = $pins[$name] }
        }
    } finally { $zip.Dispose() }
}
