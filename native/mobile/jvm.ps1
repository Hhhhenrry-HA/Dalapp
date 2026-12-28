# Windows x64 desktop JVM; new random sample only, no Android device or services.
param(
    [string]$Jbr = $env:JAVA_HOME,
    [string]$Cargo = "$env:USERPROFILE/.cargo/bin/cargo.exe"
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$env:CARGO_TARGET_DIR = Join-Path $PSScriptRoot 'target/jvm'
$env:CARGO_NET_OFFLINE = 'true'
$manifest = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../Cargo.toml')).Path
& $Cargo build --manifest-path $manifest --offline --locked --release -p dalapp-mobile
$src = Join-Path $PSScriptRoot 'android/src/com/henry/dalapp/mobile'
$work = Join-Path $env:CARGO_TARGET_DIR 'probe'
New-Item -ItemType Directory -Path $work -Force | Out-Null
& (Join-Path $Jbr 'bin/javac.exe') --release 8 -encoding UTF-8 '-Xlint:all,-options' -Werror -d $work `
    (Join-Path $src 'NativeBinding.java') (Join-Path $src 'ResidentSession.java') (Join-Path $src 'ModelBinding.java') (Join-Path $src 'ServiceConnections.java') (Join-Path $src 'HttpChannel.java') `
    (Join-Path $PSScriptRoot 'tests/JvmProbe.java') (Join-Path $PSScriptRoot 'tests/ModelProbe.java') (Join-Path $PSScriptRoot 'tests/StreamingProbe.java')
& (Join-Path $Jbr 'bin/java.exe') -Xcheck:jni "-Djava.library.path=$(Join-Path $env:CARGO_TARGET_DIR 'release')" `
    -cp $work com.henry.dalapp.mobile.JvmProbe $work
& (Join-Path $Jbr 'bin/java.exe') -Xcheck:jni "-Djava.library.path=$(Join-Path $env:CARGO_TARGET_DIR 'release')" `
    -cp $work com.henry.dalapp.mobile.StreamingProbe $work
