# Build a test-only APK from the two libraries produced by android.ps1. No adb or device access.
# Requires pwsh, JDK 21, Android SDK 35 and Build Tools 36.0.0. Use a fresh pwsh process.
param([Parameter(Mandatory)][string]$Sdk)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$tools = Join-Path $Sdk 'build-tools/36.0.0'
$platform = Join-Path $Sdk 'platforms/android-35/android.jar'
$target = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../target')).Path
$out = (New-Item -ItemType Directory -Path (Join-Path $target "apk-$([guid]::NewGuid().ToString('N'))")).FullName
$class = (New-Item -ItemType Directory -Path "$out/classes").FullName
$env:JAVA_TOOL_OPTIONS = "-Duser.home=`"$out`" -Djava.io.tmpdir=`"$out`" -Dfile.encoding=UTF-8"
$env:ANDROID_USER_HOME = $out
$env:TEMP = $out
$env:TMP = $out
javac --release 8 -Xlint:-options -cp $platform -d $class "$PSScriptRoot/java/dalapp/probe/NativeProbe.java" "$PSScriptRoot/android/ProbeRunner.java"
& "$tools/d8.bat" --lib $platform --min-api 26 --output $out "$class/dalapp/probe/NativeProbe.class" "$class/dalapp/probe/ProbeRunner.class"
& "$tools/aapt2.exe" link -I $platform --manifest "$PSScriptRoot/android/AndroidManifest.xml" -o "$out/raw.apk"
$archive = [IO.Compression.ZipFile]::Open("$out/raw.apk", 'Update')
try {
    $null = [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive, "$out/classes.dex", 'classes.dex')
    $abis = @{ 'arm64-v8a' = 'aarch64'; 'x86_64' = 'x86_64' }
    foreach ($abi in $abis.Keys) {
        $lib = 'libdalapp_embedded_probe.so'
        $src = "$target/$($abis[$abi])-linux-android/release/$lib"
        $null = [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive, $src, "lib/$abi/$lib")
    }
} finally { $archive.Dispose() }
& "$tools/zipalign.exe" -P 16 4 "$out/raw.apk" "$out/aligned.apk"
# Disposable self-signing credential; never use existing keys or a product signing config.
$env:PROBE_PASS = [guid]::NewGuid().ToString('N')
try {
    keytool -genkeypair -keystore "$out/local.p12" -alias probe -keyalg RSA -keysize 2048 -validity 2 -dname 'CN=Isolated Probe' -storepass:env PROBE_PASS
    & "$tools/apksigner.bat" sign --ks "$out/local.p12" --ks-pass env:PROBE_PASS --out "$out/probe.apk" "$out/aligned.apk"
} finally { $env:PROBE_PASS = $null }
& "$tools/apksigner.bat" verify "$out/probe.apk"
& "$tools/zipalign.exe" -c -P 16 4 "$out/probe.apk"
Get-Item -LiteralPath "$out/probe.apk" | Format-List FullName,Length
