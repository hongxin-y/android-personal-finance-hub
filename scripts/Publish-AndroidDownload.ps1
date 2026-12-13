param(
    [Parameter(Mandatory = $true)]
    [string]$Apk,
    [ValidatePattern('^[A-Za-z0-9][A-Za-z0-9.-]*$')]
    [string]$Nas = 'nas'
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'Enter-AndroidEnvironment.ps1')

$repo = Split-Path -Parent $PSScriptRoot
$site = Join-Path $repo 'deploy\android-download'
$artifact = Get-Item -LiteralPath $Apk
$tools = Join-Path $env:ANDROID_HOME 'build-tools\35.0.0'
$badging = (& (Join-Path $tools 'aapt.exe') dump badging $artifact.FullName) -join "`n"
if ($LASTEXITCODE -ne 0) { throw 'Unable to read APK package metadata.' }
$package = [regex]::Match($badging, "package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'")
$minSdk = [regex]::Match($badging, "sdkVersion:'(\d+)'")
if (-not $package.Success -or $package.Groups[1].Value -ne 'com.relos.personalfinance' -or -not $minSdk.Success) {
    throw 'The file is not a valid Android Finance APK.'
}
$signatureOutput = (& (Join-Path $tools 'apksigner.bat') verify --print-certs $artifact.FullName) -join "`n"
if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
$signer = [regex]::Matches($signatureOutput, 'certificate SHA-256 digest: ([a-fA-F0-9]{64})')
if ($signer.Count -ne 1) { throw 'A single verified APK signer is required.' }

$release = [ordered]@{
    schemaVersion = 1
    applicationId = $package.Groups[1].Value
    versionCode = [int]$package.Groups[2].Value
    versionName = $package.Groups[3].Value
    minSdk = [int]$minSdk.Groups[1].Value
    sizeBytes = $artifact.Length
    sha256 = (Get-FileHash -LiteralPath $artifact.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
    signerSha256 = $signer[0].Groups[1].Value.ToLowerInvariant()
}
$working = Join-Path $repo 'work\android-download'
if (-not (Test-Path -LiteralPath (Join-Path $repo 'work') -PathType Container)) {
    throw 'Restore the project work junction with scripts/artifacts.ps1 link.'
}
New-Item -ItemType Directory -Path $working -Force | Out-Null
$metadata = Join-Path $working ('release-' + [guid]::NewGuid().ToString('N') + '.json')
[IO.File]::WriteAllText($metadata, ($release | ConvertTo-Json), [Text.UTF8Encoding]::new($false))

try {
    $staging = (& ssh -o BatchMode=yes $Nas 'umask 077; mkdir -p ~/.local/share/android-fin-app && mktemp -d ~/.local/share/android-fin-app/.publish.XXXXXXXX')
    if ($LASTEXITCODE -ne 0 -or $staging -notmatch '^/home/[A-Za-z0-9._-]+/\.local/share/android-fin-app/\.publish\.[A-Za-z0-9]+$') {
        throw 'Unable to create the release staging directory on the NAS.'
    }
    $destination = "${Nas}:${staging}"
    & scp -q -o BatchMode=yes (Join-Path $site 'server.py') (Join-Path $site 'index.html') "$destination/"
    if ($LASTEXITCODE -ne 0) { throw 'Unable to upload the download service.' }
    & scp -q -o BatchMode=yes $metadata "$destination/release.json"
    if ($LASTEXITCODE -ne 0) { throw 'Unable to upload release metadata.' }
    & scp -q -o BatchMode=yes $artifact.FullName "$destination/upload.apk"
    if ($LASTEXITCODE -ne 0) { throw 'Unable to upload the APK.' }
    & ssh -o BatchMode=yes $Nas "umask 077; python3 '$staging/server.py' publish '$staging' && rmdir '$staging'"
    if ($LASTEXITCODE -ne 0) { throw 'NAS release publication failed.' }
} finally {
    Remove-Item -LiteralPath $metadata -ErrorAction SilentlyContinue
}
