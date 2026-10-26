# Dot-source this file to configure this PowerShell session for Android builds.
$financePreviousErrorActionPreference = $ErrorActionPreference
try {
$ErrorActionPreference = 'Stop'
$financeJdk = [Environment]::GetEnvironmentVariable('JAVA_HOME', 'User')
$financeSdk = [Environment]::GetEnvironmentVariable('ANDROID_HOME', 'User')
if (-not $financeJdk) { $financeJdk = $env:JAVA_HOME }
if (-not $financeSdk) { $financeSdk = $env:ANDROID_HOME }
if (-not $financeJdk -or -not (Test-Path -LiteralPath (Join-Path $financeJdk 'bin\javac.exe'))) {
    throw 'JAVA_HOME must identify an installed JDK 17.'
}
if (-not $financeSdk -or -not (Test-Path -LiteralPath (Join-Path $financeSdk 'platforms\android-35\android.jar'))) {
    throw 'ANDROID_HOME must identify an SDK containing Android Platform 35.'
}
$env:JAVA_HOME = $financeJdk
$env:ANDROID_HOME = $financeSdk
$env:ANDROID_SDK_ROOT = $financeSdk
$financeTools = @(
    (Join-Path $financeJdk 'bin'),
    (Join-Path $financeSdk 'platform-tools'),
    (Join-Path $financeSdk 'cmdline-tools\latest\bin'),
    (Join-Path $financeSdk 'emulator')
)
$env:Path = ($financeTools -join ';') + ';' + $env:Path
Write-Host "JDK: $env:JAVA_HOME"
Write-Host "SDK: $env:ANDROID_HOME"
} finally {
    # Dot-sourcing must not make later native compiler stderr terminate a build.
    $ErrorActionPreference = $financePreviousErrorActionPreference
    Remove-Variable financePreviousErrorActionPreference -ErrorAction SilentlyContinue
}
