# Compatibility launcher. Gradle merges AndroidX resources and provider metadata.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$PlatformJar,
    [Parameter(Mandatory)][string]$BuildTools,
    [string]$D8Jar,
    [string]$CompilerLib,
    [Parameter(Mandatory)][string]$JdkPath,
    [Parameter(Mandatory)][string]$OutputApk,
    [string]$SigningKey
)

$ErrorActionPreference = 'Stop'

function Run-Checked {
    param([Parameter(Mandatory)][string]$Executable, [Parameter(Mandatory)][string[]]$Arguments)
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$(Split-Path -Leaf $Executable) exited with code $LASTEXITCODE"
    }
}

$project = Split-Path -Parent $PSScriptRoot
$app = Join-Path $project 'app'
$build = Join-Path $app 'build\sdk-cli'
$java = Join-Path $JdkPath 'bin\java.exe'
$keytool = Join-Path $JdkPath 'bin\keytool.exe'
$aapt = Join-Path $BuildTools 'aapt2.exe'
$zipalign = Join-Path $BuildTools 'zipalign.exe'
$signer = Join-Path $BuildTools 'lib\apksigner.jar'
$output = [System.IO.Path]::GetFullPath($OutputApk)
New-Item -ItemType Directory -Path (Split-Path -Parent $output) -Force | Out-Null
$platform = Get-Item -LiteralPath $PlatformJar -ErrorAction Stop
$sdk = $platform.Directory.Parent.Parent.FullName
if ($SigningKey) {
    $signingKey = (Resolve-Path -LiteralPath $SigningKey -ErrorAction Stop).Path
} else {
    $keyDir = Join-Path $project '.signing'
    New-Item -ItemType Directory -Path $keyDir -Force | Out-Null
    $signingKey = Join-Path $keyDir 'peacemode-debug.p12'
    $legacyKey = Join-Path $build 'peacemode-debug.p12'
    if (!(Test-Path -LiteralPath $signingKey) -and (Test-Path -LiteralPath $legacyKey -PathType Leaf)) {
        Copy-Item -LiteralPath $legacyKey -Destination $signingKey
    }
}
if (!(Test-Path -LiteralPath $signingKey)) {
    Run-Checked $keytool @('-genkeypair', '-keystore', $signingKey, '-storetype', 'PKCS12',
        '-storepass', 'android', '-keypass', 'android', '-alias', 'androiddebugkey',
        '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000', '-dname', 'CN=PeaceMode Debug,O=PeaceMode,C=IN')
}
$previousJava = $env:JAVA_HOME
$previousSdk = $env:ANDROID_HOME
try {
    $env:JAVA_HOME = $JdkPath
    $env:ANDROID_HOME = $sdk
    Run-Checked (Join-Path $project 'gradlew.bat') @('-p', $project, ':app:assembleDebug',
        "-Pandroid.injected.signing.store.file=$signingKey", '-Pandroid.injected.signing.store.password=android',
        '-Pandroid.injected.signing.key.alias=androiddebugkey', '-Pandroid.injected.signing.key.password=android')
} finally {
    $env:JAVA_HOME = $previousJava
    $env:ANDROID_HOME = $previousSdk
}
$signed = Join-Path $app 'build\outputs\apk\debug\app-debug.apk'
Run-Checked $java @('-jar', $signer, 'verify', '--verbose', '--print-certs', $signed)
Run-Checked $zipalign @('-c', '4', $signed)
Run-Checked $aapt @('dump', 'badging', $signed)
if ($signed -ne $output) { Copy-Item -LiteralPath $signed -Destination $output -Force }
