# Local runs use only installed tools and caches. Cloud dependency resolution
# is opt-in on the GitHub-hosted verification runner. No device or signing.
param(
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$Jbr = $env:JAVA_HOME,
    [string]$Ndk,
    [string]$Gradle,
    [switch]$Tests,
    [switch]$Product,
    [string]$ProxyArchive,
    [switch]$WithNetwork,
    [string]$AndroidTestRuntime,
    [string]$Tools,
    [switch]$Cloud,
    [string]$Cargo = "$env:USERPROFILE/.cargo/bin/cargo.exe",
    [string]$LinuxApkRoot,
    [string]$LinuxManifestSha256,
    [string]$Python = 'python'
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$bundle = $PSBoundParameters.ContainsKey('LinuxApkRoot')
if ($Cloud -and (!$Product -or !$Tests -or $env:GITHUB_ACTIONS -ne 'true' -or $env:RUNNER_ENVIRONMENT -ne 'github-hosted')) {
    throw 'Cloud mode is limited to hosted product verification'
}
$platform = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot '../../gradle/android-targets.json') | ConvertFrom-Json -AsHashtable
if (!$Ndk) { $Ndk = Join-Path $Sdk "ndk/$($platform.Ndk)" }
if (!$Tools) { $Tools = $platform.BuildTools }
if ($ProxyArchive -and !$Product) { throw 'Proxy input belongs to the product candidate only' }
if ($WithNetwork -and (!$Product -or !$ProxyArchive)) { throw 'Network builds require the product and the pinned proxy package' }
if ($bundle -xor $PSBoundParameters.ContainsKey('LinuxManifestSha256')) {
    Write-Error -Message 'LinuxApkRoot and LinuxManifestSha256 must be provided together' `
        -ErrorId 'LINUX_ASSET_PARAMETER_PAIR' -Category InvalidArgument
}
if ($bundle -and ([string]::IsNullOrWhiteSpace($LinuxApkRoot) -or $LinuxManifestSha256 -cnotmatch '\A[a-f0-9]{64}\z')) {
    throw 'Expected a Linux APK source tree and an independent lowercase manifest digest'
}

function Assert-AssetBytes([IO.Stream]$stream, [long]$size, [string]$sha256, [IO.Stream]$destination) {
    $hash = [Security.Cryptography.IncrementalHash]::CreateHash([Security.Cryptography.HashAlgorithmName]::SHA256)
    try {
        $buffer = [byte[]]::new(32768)
        $remaining = $size
        while ($remaining -gt 0) {
            $count = $stream.Read($buffer, 0, [int][math]::Min($remaining, $buffer.Length))
            if (!$count) { throw 'Linux asset is shorter than its verified size' }
            $hash.AppendData($buffer, 0, $count)
            if ($null -ne $destination) { $destination.Write($buffer, 0, $count) }
            $remaining -= $count
        }
        if ($stream.ReadByte() -ne -1) { throw 'Linux asset is longer than its verified size' }
        $actual = [Convert]::ToHexString($hash.GetHashAndReset()).ToLowerInvariant()
        if ($actual -cne $sha256) { throw 'Linux asset digest mismatch' }
    } finally { $hash.Dispose() }
}

function Copy-VerifiedAsset($asset) {
    $source = [IO.File]::OpenRead($asset.Source)
    try {
        if ($source.Length -ne $asset.Size) { throw 'Linux asset input length changed' }
        $staged = [IO.File]::Open($asset.Staged, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
        try { Assert-AssetBytes $source $asset.Size $asset.Sha256 $staged } finally { $staged.Dispose() }
    } finally { $source.Dispose() }
}

$release = Join-Path $PSScriptRoot '../distribution/release.py'
if ($bundle) {
    # First validate the caller's exact tree and the actual ELF bytes, not just their names.
    & $Python -I -B $release verify-assets $LinuxApkRoot $LinuxManifestSha256
}

$manifest = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../Cargo.toml')).Path
$bin = (Resolve-Path -LiteralPath (Join-Path $Ndk 'toolchains/llvm/prebuilt/windows-x86_64/bin')).Path
$android = Join-Path $PSScriptRoot 'android'
$buildDir = 'gradle/build'
if ($Product) {
    $android = Join-Path $PSScriptRoot 'product'
    $buildDir = 'product/app'
}
$env:CARGO_TARGET_DIR = Join-Path $PSScriptRoot 'target'
$env:CARGO_NET_OFFLINE = 'true'
$env:JAVA_HOME = $Jbr
$out = Join-Path $env:CARGO_TARGET_DIR 'android-package'
$env:ANDROID_HOME = $Sdk
if ($Cloud) {
    $Gradle = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../../gradlew.bat')).Path
} elseif (!$Gradle) {
    $gradleHome = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $env:USERPROFILE '.gradle' }
    $localGradle = @(Get-Item -Path (Join-Path $gradleHome 'wrapper/dists/gradle-9.6.0-bin/*/gradle-9.6.0/bin/gradle.bat'))
    if ($localGradle.Count -ne 1) { throw 'Specify a local Gradle 9.6.0 using -Gradle' }
    $Gradle = $localGradle[0].FullName
}
$toolsDir = (Resolve-Path -LiteralPath (Join-Path $Sdk "build-tools/$Tools")).Path
$expectedSymbols = 'upgrade37','start','startWith','browser','networkSettings','previewTool','toolSettings','editService','retireService','configureResource','removeResource','discoverModels','configureService','removeService','startBound','provisionService','importDocument','workspaceDocument','exchange','issueForwarder','forward','destroyForwarder','close','wake','readable','sample'
$expectedSymbols += 'speech','portraits','documentPreview','repair37','releaseInfo'
$abis = $platform.Targets

function Assert-AndroidElf($headers, $target, [string]$label) {
    $machine = [regex]::Escape($target.Machine)
    if (!($headers -match "Machine:\s+$machine\s*$") -or !($headers -match "Class:\s+ELF64\s*$")) {
        throw "Unexpected ELF architecture: $label"
    }
    $segments = @($headers -match '^\s*LOAD\s')
    if (!$segments -or ($segments -notmatch '\s0x4000\s*$')) { throw "ELF alignment: $label" }
}

foreach ($triple in $abis.Keys) {
    $prefix = $triple.Replace('-', '_')
    $cc = (Resolve-Path -LiteralPath (Join-Path $bin "${triple}26-clang.cmd")).Path
    Set-Item "env:CC_$prefix" $cc
    Set-Item "env:AR_$prefix" (Join-Path $bin 'llvm-ar.exe')
    Set-Item "env:CARGO_TARGET_$($prefix.ToUpperInvariant())_LINKER" $cc
    Set-Item "env:CARGO_TARGET_$($prefix.ToUpperInvariant())_RUSTFLAGS" '-C link-arg=-Wl,-z,max-page-size=16384'
    & $Cargo build --manifest-path $manifest --offline --locked --release --target $triple -p dalapp-mobile
    $lib = Get-Item -LiteralPath (Join-Path $env:CARGO_TARGET_DIR "$triple/release/libdalapp_mobile.so")
    $elf = & (Join-Path $bin 'llvm-readelf.exe') --file-header --program-headers --dynamic --dyn-syms --wide $lib.FullName
    Assert-AndroidElf $elf $abis[$triple] $triple
    $jni = @($elf -match 'Java_com_henry_dalapp_mobile_NativeBinding_')
    if ($jni.Count -ne $expectedSymbols.Count) { throw "Unexpected JNI export count: $triple" }
    foreach ($symbol in $expectedSymbols) {
        if (!($jni -match "Java_com_henry_dalapp_mobile_NativeBinding_${symbol}$")) { throw "Missing JNI export: $symbol" }
    }
    "$triple : $($lib.Length) bytes"
    $elf | Select-String 'Machine:|NEEDED| LOAD |Java_com_henry_dalapp_mobile_NativeBinding_'
}

$work = Join-Path $out ([guid]::NewGuid().ToString('N'))
$generated = Join-Path $work 'generated'
New-Item -ItemType Directory -Path $generated | Out-Null
$payloadEntries = @()
if ($ProxyArchive) {
    . (Join-Path $PSScriptRoot 'proxy-input.ps1')
    $payloadEntries += @(Copy-ProxyInput $ProxyArchive $work $abis)
}
$javaIndex = 'null'
if ($bundle) {
    $namespace = 'assets/dalapp-host-linux'
    $sourceRoot = Join-Path (Resolve-Path -LiteralPath $LinuxApkRoot).Path $namespace
    $stageApk = Join-Path $work 'candidate-input/apk'
    $stageRoot = Join-Path $stageApk $namespace
    New-Item -ItemType Directory -Path $stageRoot | Out-Null
    $manifestPath = Join-Path $sourceRoot 'manifest.json'
    $manifestSize = (Get-Item -LiteralPath $manifestPath).Length
    if ($manifestSize -lt 1 -or $manifestSize -gt 4096) { throw 'Invalid Linux manifest size' }
    $assetManifest = [pscustomobject]@{
        Name = "$namespace/manifest.json"; Source = $manifestPath; Staged = Join-Path $stageRoot 'manifest.json'
        Size = $manifestSize; Sha256 = $LinuxManifestSha256
    }
    Copy-VerifiedAsset $assetManifest
    $payloadEntries += $assetManifest
    # These bytes already match the independent pin. Derive only sizes and digests from them.
    $index = [IO.File]::ReadAllText($assetManifest.Staged) | ConvertFrom-Json -AsHashtable -Depth 10
    foreach ($arch in 'amd64','arm64') {
        $entry = $index.targets[$arch]
        $asset = [pscustomobject]@{
            Name = "$namespace/$($entry.file)"; Source = Join-Path $sourceRoot $entry.file; Staged = Join-Path $stageRoot $entry.file
            Size = [long]$entry.size; Sha256 = $entry.sha256
        }
        Copy-VerifiedAsset $asset
        $payloadEntries += $asset
    }
    # Validate again on the local snapshot actually used for ZIP assembly and code generation.
    & $Python -I -B $release verify-assets $stageApk $LinuxManifestSha256
    $stamps = foreach ($item in ($payloadEntries | Where-Object { $_.Name.StartsWith("$namespace/") })) {
        "new LinuxPackageAssets.Stamp($($item.Size)L, `"$($item.Sha256)`")"
    }
    $javaIndex = "new LinuxPackageAssets.Index($($stamps -join ', '))"
}
$catalogDir = Join-Path $generated 'com/henry/dalapp/mobile'
New-Item -ItemType Directory -Path $catalogDir | Out-Null
@"
package com.henry.dalapp.mobile;
final class LinuxAssetCatalog {
    private LinuxAssetCatalog() {}
    static final LinuxPackageAssets.Index INDEX = $javaIndex;
}
"@ | Set-Content -LiteralPath (Join-Path $catalogDir 'LinuxAssetCatalog.java') -Encoding utf8NoBOM

$aapt2 = Join-Path $toolsDir 'aapt2.exe'
foreach ($triple in $abis.Keys) {
    $lib = Join-Path $env:CARGO_TARGET_DIR "$triple/release/libdalapp_mobile.so"
    $folder = Join-Path $work "lib/$($abis[$triple].Abi)"
    [IO.Directory]::CreateDirectory($folder) | Out-Null
    Copy-Item -LiteralPath $lib -Destination $folder
    $payloadEntries += [pscustomobject]@{
        Name = "lib/$($abis[$triple].Abi)/libdalapp_mobile.so"
        Size = (Get-Item -LiteralPath $lib).Length; Sha256 = (Get-FileHash -LiteralPath $lib).Hash.ToLowerInvariant()
    }
}
$flags = @('--no-configuration-cache','--console=plain','-p',$android,"-PmobileInput=$work",
    "-PmobileAbis=$($abis.Values.Abi -join ',')",':packageRelease')
if ($Cloud) {
    $flags += @('-PverifyCandidate=true','--continue','--stacktrace')
} else {
    $flags += '--offline'
}
if ($WithNetwork) { $flags += '-PwithNetwork=true' }
if ($Tests) {
    # The host tests exercise the selected Android entry against this checkout's actual desktop JNI library.
    & $Cargo build --manifest-path $manifest --offline --locked --release -p dalapp-mobile --target-dir (Join-Path $env:CARGO_TARGET_DIR 'jvm')
    if (!$Cloud) {
        if (!$AndroidTestRuntime) {
            $AndroidTestRuntime = Join-Path $env:USERPROFILE '.m2/repository/org/robolectric/android-all-instrumented/15-robolectric-14663667-2-i7'
        }
        $flags += "-PandroidTestRuntime=$((Resolve-Path -LiteralPath $AndroidTestRuntime).Path)"
    }
    $flags += ':testReleaseUnitTest'
}
function Publish-AndroidImage([string]$version, [string]$code) {
    $payloadEntries = @($script:payloadEntries)
    if ($version) {
        if (!$Cloud -or !$bundle -or !$WithNetwork -or !$Tests -or $code -notmatch '^[1-9][0-9]*$' -or
            $version -notmatch '^\d+\.\d+\.\d+$') { throw 'Incomplete release inputs' }
        $flags = $script:flags + @("-PhandoverVersion=$version","-PhandoverCode=$code")
    }
    & $Gradle @flags
    $built = @(Get-Item -Path (Join-Path $env:CARGO_TARGET_DIR "$buildDir/outputs/apk/release/*-unsigned.apk"))
    if ($built.Count -ne 1) { throw 'Expected one unsigned release APK' }
    $apk = Join-Path $work 'dalapp-mobile-unsigned-aligned.apk'
    if ($Product) {
        $apk = Join-Path $work 'dalapp-product-unsigned-aligned.apk'
        if ($version) { $apk = Join-Path $work 'dalapp-upgrade-unsigned-aligned.apk' }
        $merged = Join-Path $env:CARGO_TARGET_DIR "$buildDir/intermediates/assets/release/mergeReleaseAssets"
        foreach ($asset in Get-ChildItem -LiteralPath $merged -Recurse -File) {
            $path = [IO.Path]::GetRelativePath($merged, $asset.FullName).Replace('\','/')
            if ($ProxyArchive -and $path -in 'mihomo/LICENSE.txt','mihomo/SOURCE.txt') { continue }
            if ($bundle -and $path.StartsWith('dalapp-host-linux/') -and "assets/$path" -cin $payloadEntries.Name) { continue }
            if ($path -notmatch '^(?:PublicSuffixDatabase\.list$|china-rules/|dalapp-browser/)') { throw "Unexpected Android asset: $path" }
            $payloadEntries += [pscustomobject]@{
                Name = "assets/$path"; Size = $asset.Length
                Sha256 = (Get-FileHash -LiteralPath $asset.FullName).Hash.ToLowerInvariant()
            }
        }
    }
    $zipalign = Join-Path $toolsDir 'zipalign.exe'
    $packagedManifest = Join-Path $env:CARGO_TARGET_DIR "$buildDir/intermediates/packaged_manifests/release/processReleaseManifestForPackage/AndroidManifest.xml"
    [xml]$packaged = Get-Content -Raw -Encoding utf8 -LiteralPath $packagedManifest
    $extract = $packaged.manifest.application.GetAttribute('extractNativeLibs', 'http://schemas.android.com/apk/res/android')
    $expectedExtraction = ([bool]$ProxyArchive).ToString().ToLowerInvariant()
    if ($extract -cne $expectedExtraction) { throw 'Native library loading mode does not match the selected package' }
    if ($ProxyArchive) {
        # Align any remaining stored entries before signing.
        & $zipalign -P 16 4 $built[0].FullName $apk
    } else {
        Copy-Item -LiteralPath $built[0].FullName -Destination $apk
    }
    $alignment = & $zipalign -c -P 16 -v 4 $apk
    $alignment | Select-String '\.so |Verification'
    foreach ($triple in $abis.Keys) {
        $abi = $abis[$triple].Abi
        $libraries = @('libandroidx.graphics.path.so')
        foreach ($library in $libraries) {
            $pathEntry = "lib/$abi/$library"
            $dependency = Join-Path $env:CARGO_TARGET_DIR "$buildDir/intermediates/stripped_native_libs/release/stripReleaseDebugSymbols/out/$pathEntry"
            $headers = & (Join-Path $bin 'llvm-readelf.exe') --file-header --program-headers --wide $dependency
            Assert-AndroidElf $headers $abis[$triple] $pathEntry
            $payloadEntries += [pscustomobject]@{
                Name = $pathEntry; Size = (Get-Item -LiteralPath $dependency).Length
                Sha256 = (Get-FileHash -LiteralPath $dependency).Hash.ToLowerInvariant()
            }
        }
        if ($ProxyArchive) {
            $headers = & (Join-Path $bin 'llvm-readelf.exe') --file-header --program-headers --wide (Join-Path $work "lib/$abi/libmihomo.so")
            Assert-AndroidElf $headers $abis[$triple] "$abi/libmihomo.so"
        }
    }
    $actual = [IO.Compression.ZipFile]::OpenRead($apk)
    try {
        # WorkManager / Compose may add baseline profiles, not host payloads.
        $assets = @($actual.Entries | Where-Object { $_.FullName -match '^(?:assets|lib)(?:[\\/]|$)' -and $_.FullName -cnotmatch '^assets/dexopt/baseline\.profm?$' })
        if ($assets.Count -ne $payloadEntries.Count) { throw 'Unexpected APK asset tree' }
        foreach ($source in $payloadEntries) {
            $entries = @($assets | Where-Object { $_.FullName -ceq $source.Name })
            if ($entries.Count -ne 1 -or $entries[0].Length -ne $source.Size) { throw 'Invalid APK asset entry' }
            if ($source.Name -like 'lib/*') {
                if ($ProxyArchive) {
                    if ($entries[0].CompressedLength -ge $source.Size) { throw "Expected compressed library: $($source.Name)" }
                } else {
                    # Direct loading requires both a stored entry and 16 KiB alignment.
                    $entry = [regex]::Escape($source.Name)
                    if (!($alignment -match "\s${entry} \(OK\)\s*$")) { throw "Missing stored, aligned native library: $entry" }
                }
            }
            $stream = $entries[0].Open()
            try { Assert-AssetBytes $stream $source.Size $source.Sha256 } finally { $stream.Dispose() }
        }
        $descriptors = foreach ($entry in $actual.Entries) {
            if ($entry.FullName -cnotmatch '^classes[0-9]*\.dex$') { continue }
            $dexFile = Join-Path $work "$version-$($entry.FullName)"
            [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $dexFile)
            & (Join-Path $toolsDir 'dexdump.exe') -f $dexFile | Select-String 'Class descriptor.*L(com/henry/dalapp/|androidx/(room|navigation3)/)'
        }
        $required = if ($Product) {
            # checkProductGraph verifies Room is reachable only through WorkManager.
            if ($descriptors -match 'Landroidx/navigation3/|Lcom/henry/dalapp/tasks/') {
                throw 'Retired task execution or navigation in product candidate'
            }
            if ($descriptors -match '/mobile/(PanelActivity|HomePanel|ServicePanelKt);') { throw 'Probe screen in product candidate' }
            if ($descriptors -match '/agent/(ModelCapabilitiesInference|ModelCapabilitiesKt|ModelFamily|ClaudeModel)[;$]') {
                throw 'Retired Kotlin model capability inference in Android shell'
            }
            if ($descriptors -match '/(model/WorkspacePath|ui/components/WorkspaceFileDeliveryKt|feature/environment/(WorkspaceViewModel|AssistantFiles)|env/LocalDirectoryWorkspace)[;$]') {
                throw 'Retired Kotlin workspace access in Android shell'
            }
            if ($descriptors -match '/(storage/(ReplyVersion[^/;]*|ConversationBranch)|feature/chat/(Hosted)?ReplyVersionsUiKt)[;$]') {
                throw 'Retired reply archive in product candidate'
            }
            if ($descriptors -match '/(agent/(AgentRunner|AgentControl|ContextCompactor|DirectLlmClient|LlmAdapter|LlmChatRequest|LlmTurn|GroupTurn|TaskPlanTool)|storage/(DalappDatabase[^/;]*|DalappRepository|MailEvent|WorkDesk|LiveHistory|TurnHandle|TurnBridge|GroupStore|GroupStoreKt|ChangedPositions)|feature/chat/(RunLog|PhoneOutbox|WorkToolsKt)|tasks/TaskStore)[;$]') {
                throw 'Retired Kotlin execution or storage in Android shell'
            }
            'MainActivity','ui/screens/SshTerminalKt','mobile/JschChannel',
            'ui/screens/VpsScreenKt','mobile/AndroidLinuxPackages',
            'feature/chat/LocalChat','feature/chat/ChatScreenKt','feature/chat/ContextControlsKt',
            'feature/chat/GroupChatScreenKt','feature/chat/GroupBinding','feature/chat/GroupDetailsScreenKt',
            'feature/chat/TaskEditorScreenKt','feature/chat/TaskBinding','TaskWakeJob','TaskSystem',
            'MaintenanceWorker','feature/chat/TaskCenterScreenKt','feature/providers/PresetsScreenKt','feature/providers/ProviderDetailScreenKt',
            'mobile/AndroidUpdates','integration/SelectedTextActivity',
            'feature/chat/SendingBubbleKt','feature/chat/WorkPickerKt',
            'storage/DeviceMail','storage/PrivateChat','storage/TurnRef','storage/ReplyFrame','storage/WorkPage',
            'feature/providers/ProvidersViewModel','mobile/AndroidResident','mobile/AndroidHttp','mobile/AssistantModels','mobile/NativeBinding'
        } else {
            $panelClasses = 'ModelBinding','AndroidLinuxPackages','NotificationReply','MobileWakeJob','PanelActivity','PanelReview','ReviewPreview','StaticHtml','StaticPage','ForegroundBrowser','BrowserPanelKt','PrivateReply','SaveLocalDocument','ServicePanelKt','Recovery','PanelReader','PanelDictation','CameraOutputProvider'
            $panelClasses | ForEach-Object { "mobile/$_" }
        }
        foreach ($expected in $required) {
            if (!($descriptors -match "Lcom/henry/dalapp/$expected;")) { throw "Missing mobile DEX entry: $expected" }
        }
        if ($descriptors -match '/(JvmProbe|ModelProbe|StreamingProbe|LinuxPackageProbe|MobilePlatformTest|PanelJourneyTest|PanelScreenTest|StaticHtmlTest|PanelReaderTest|PanelDictationTest|DisposableOwner|DisposableConnections|OriginalProvidersTest|[^/;]*JourneyTest|OriginalScreenJourney|ResidentFixture|PreviewApplication)[;$]') {
            throw 'Test fixture in release DEX'
        }
        if ($Product) { 'Android DEX: original chat, model selector, providers, groups, tasks, outbox, work threads, Rust resident present; retired executors, panel and fixtures absent' }
        else { 'Android DEX: bridges, worker and panel present; JVM fixtures absent' }
    } finally { $actual.Dispose() }
    if ($bundle) { 'APK Linux assets match verified input manifest and both binaries' }
    else { 'APK Linux assets unavailable: no bundle requested' }
    # Assert the packaged manifest, including permissions merged from dependencies.
    $permissions = & $aapt2 dump permissions $apk
    if (!($permissions -match "'android\.permission\.POST_NOTIFICATIONS'") -or
        !($permissions -match "'android\.permission\.RECORD_AUDIO'")) { throw 'Incomplete Android permission report' }
    if ([bool]($permissions -match "'android\.permission\.INTERNET'") -ne [bool]$WithNetwork) {
        throw 'APK network permission does not match build selection'
    }
    if ($permissions -match "'android\.permission\.(CAMERA|READ_EXTERNAL_STORAGE|WRITE_EXTERNAL_STORAGE|MANAGE_EXTERNAL_STORAGE|READ_MEDIA_[A-Z_]+)'") {
        throw 'Unexpected camera or storage permission in isolated APK'
    }
    $badging = & $aapt2 dump badging $apk
    if ($Product) {
        $identity = if ($version) {
            "com.henry.dalapp' versionCode='$code' versionName='$version"
        } else { "com.henry.dalapp.localcandidate" }
        if (!($badging -match ("^package: name='" + [regex]::Escape($identity) + "'")) -or
            !($badging -match "^launchable-activity: name='com\.henry\.dalapp\.MainActivity'") -or
            ([bool]($permissions -match "'android\.permission\.ACCESS_LOCAL_NETWORK'") -ne [bool]$WithNetwork) -or
            ([bool]($permissions -match "'android\.permission\.REQUEST_INSTALL_PACKAGES'") -ne [bool]$WithNetwork)) {
            throw 'Unexpected Android product manifest'
        }
        (Get-FileHash -LiteralPath $apk).Hash
    }
    $badging
    "unsigned artifact: $apk"
}
Publish-AndroidImage '' ''
if ($env:DALAPP_VERSION) { Publish-AndroidImage $env:DALAPP_VERSION $env:DALAPP_VERSION_CODE }
