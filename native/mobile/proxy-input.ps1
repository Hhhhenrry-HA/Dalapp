# Read only the pinned, unmodified CLI and notices from a local ZIP.
# The input can also be a released APK. No DEX, manifest or application data is used.
function Copy-ProxyInput([string]$archive, [string]$work, $targets) {
    $pins = @{
        'assets/mihomo/LICENSE.txt' = '3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986'
        'assets/mihomo/SOURCE.txt' = 'ad1aad51d741b3da163b39871041331d6741df8c9d23ba9b3a2a5ae60700a522'
    }
    $zip = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $archive).Path)
    try {
        foreach ($target in $targets.Values) { $pins["lib/$($target.Abi)/libmihomo.so"] = $target.BinarySha256 }
        foreach ($name in $pins.Keys) {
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
