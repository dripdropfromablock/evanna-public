param(
    [Parameter(Mandatory)][ValidatePattern('^emulator-\d+$')][string]$DeviceSerial,
    [string]$Adb = 'adb.exe'
)

$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$qaPackage = 'com.evanna.player.sourcesqa'
$testPackage = "$qaPackage.test"

function Read-BuiltApk([string]$OutputDirectory, [string]$PackageName) {
    $metadata = Get-Content -Raw -LiteralPath (Join-Path $OutputDirectory 'output-metadata.json') | ConvertFrom-Json
    if ($metadata.applicationId -cne $PackageName -or $metadata.elements.Count -ne 1) {
        throw "Expected exactly one APK for $PackageName."
    }
    Join-Path $OutputDirectory $metadata.elements[0].outputFile
}

Push-Location $project
try {
    $abi = & $Adb -s $DeviceSerial shell getprop ro.product.cpu.abi
    if ($LASTEXITCODE -ne 0 -or @($abi).Count -ne 1 -or $abi.Trim() -ne 'x86_64') {
        throw 'Start an x86_64 Android emulator before running Sources QA.'
    }

    & .\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest -PevannaSourcesQa=true -PevannaAbiSplits=false
    if ($LASTEXITCODE -ne 0) { throw 'Could not build Sources QA APKs.' }

    $appApk = Read-BuiltApk 'app/build/outputs/apk/debug' $qaPackage
    $testApk = Read-BuiltApk 'app/build/outputs/apk/androidTest/debug' $testPackage
    & $Adb -s $DeviceSerial install -r -g $appApk
    if ($LASTEXITCODE -ne 0) { throw 'Could not install Sources QA.' }
    & $Adb -s $DeviceSerial install -r -t $testApk
    if ($LASTEXITCODE -ne 0) { throw 'Could not install the Sources QA instrumentation.' }

    # Each run starts with an empty copy of the disposable QA app.
    $reset = & $Adb -s $DeviceSerial shell pm clear $qaPackage
    if ($LASTEXITCODE -ne 0 -or ($reset -join "`n").Trim() -ne 'Success') {
        throw 'Could not reset Sources QA for a fresh test.'
    }
    $reply = & $Adb -s $DeviceSerial shell am instrument -w -e probe sources-playback `
        "$testPackage/com.evanna.player.playback.UsbAdapterProbe"
    $exitCode = $LASTEXITCODE
    $reply | Write-Output
    $result = $reply -join "`n"
    if ($exitCode -ne 0 -or $result -notmatch '(?m)^INSTRUMENTATION_CODE:\s*-1\s*$' -or
        $result -notmatch '(?m)^INSTRUMENTATION_RESULT:\s*report=PASS:' -or
        $result -match '(?m)^INSTRUMENTATION_RESULT:\s*failure=') {
        throw 'The Sources playback test failed.'
    }
} finally {
    Pop-Location
}
