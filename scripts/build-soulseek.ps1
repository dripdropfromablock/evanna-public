param(
    [ValidateSet('arm64-v8a','armeabi-v7a','x86','x86_64')][string[]]$Abi = @('arm64-v8a','armeabi-v7a','x86','x86_64'),
    [switch]$Tests,
    [string]$Device = 'emulator-5554'
)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$toolchain = 'stable-x86_64-pc-windows-gnu'
$rustRoot = Join-Path $env:USERPROFILE ".rustup/toolchains/$toolchain"
$env:PATH = (Join-Path $rustRoot 'lib/rustlib/x86_64-pc-windows-gnu/bin/self-contained') + ';' + $env:PATH
$sdkRoot = Join-Path $env:LOCALAPPDATA 'Android/Sdk'
$ndkBin = Join-Path $sdkRoot 'ndk/28.2.13676358/toolchains/llvm/prebuilt/windows-x86_64/bin'
if (!(Test-Path -LiteralPath $ndkBin)) { throw 'Install Android NDK 28.2.13676358 before building the native engine.' }
$manifest = Join-Path $projectRoot 'native/soulseek/Cargo.toml'
$targets = @{
    'arm64-v8a' = @('aarch64-linux-android','aarch64-linux-android28-clang.cmd')
    'armeabi-v7a' = @('armv7-linux-androideabi','armv7a-linux-androideabi28-clang.cmd')
    'x86' = @('i686-linux-android','i686-linux-android28-clang.cmd')
    'x86_64' = @('x86_64-linux-android','x86_64-linux-android28-clang.cmd')
}
function Invoke-AndroidTests([string]$TestManifest, [string[]]$Selection, [string]$Name, [string]$Filter = '') {
    $env:CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER = Join-Path $ndkBin 'x86_64-linux-android28-clang.cmd'
    $artifacts = & cargo "+$toolchain" test --manifest-path $TestManifest --target x86_64-linux-android --no-run --locked --message-format=json @Selection
    if ($LASTEXITCODE -ne 0) { throw "Could not compile $Name" }
    $binary = $artifacts | ForEach-Object { try { $_ | ConvertFrom-Json } catch {} } |
        Where-Object { $_.reason -eq 'compiler-artifact' -and $_.executable } | Select-Object -Last 1 -ExpandProperty executable
    if (!$binary) { throw "Missing executable for $Name" }
    $adb = Join-Path $sdkRoot 'platform-tools/adb.exe'
    if ($Device -notmatch '^emulator-\d+$') { throw 'These disposable fixtures are restricted to an explicitly selected emulator.' }
    & $adb -s $Device push $binary "/data/local/tmp/$Name"
    if ($LASTEXITCODE -ne 0) { throw 'Test upload failed' }
    & $adb -s $Device shell chmod 700 "/data/local/tmp/$Name"
    & $adb -s $Device shell "TMPDIR=/data/local/tmp /data/local/tmp/$Name --test-threads=1 $Filter"
    if ($LASTEXITCODE -ne 0) { throw "$Name failed on Android" }
}
if ($Tests) {
    Invoke-AndroidTests $manifest @('--lib') 'evanna-soulseek-bridge-tests'
    $upstream = Join-Path $projectRoot 'third_party/soulseek-rs/Cargo.toml'
    Invoke-AndroidTests $upstream @('--test','resume_e2e') 'evanna-soulseek-resume-tests'
    Invoke-AndroidTests $upstream @('--lib') 'evanna-soulseek-framing-tests' 'phone_reader_rejects'
}
foreach ($architecture in $Abi) {
    $target,$compiler = $targets[$architecture]
    $linkerKey = 'CARGO_TARGET_' + $target.ToUpperInvariant().Replace('-','_') + '_LINKER'
    [Environment]::SetEnvironmentVariable($linkerKey, (Join-Path $ndkBin $compiler), 'Process')
    $env:RUSTFLAGS = '-C link-arg=-Wl,-z,max-page-size=16384'
    & cargo "+$toolchain" build --manifest-path $manifest --target $target --release --locked
    if ($LASTEXITCODE -ne 0) { throw "Soulseek build failed for $architecture" }
    $outputDirectory = Join-Path $projectRoot ".tools/native-acquisition/jni/$architecture"
    New-Item -ItemType Directory -Path $outputDirectory -Force | Out-Null
    Copy-Item -LiteralPath (Join-Path $projectRoot "native/soulseek/target/$target/release/libevanna_soulseek.so") -Destination $outputDirectory
    Write-Output "Built Soulseek engine: $architecture"
}
