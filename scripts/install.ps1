[CmdletBinding()]
param(
    [ValidatePattern('^\d+\.\d+\.\d+$')][string]$Version = '0.5.0',
    [string]$InstallRoot = (Join-Path $env:LOCALAPPDATA 'Programs\DevSkipper\CLI'),
    [string]$AssetDirectory,
    [switch]$AddToPath
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
if ($env:OS -ne 'Windows_NT') { throw 'Use install.sh on Linux or macOS.' }
$root = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($InstallRoot)
$dest = Join-Path $root $Version
if (Test-Path -LiteralPath $dest) { throw "Already exists. Use another -InstallRoot or check $dest." }
$zip = "DevSkipper-$Version-windows-x64.zip"
$base = "https://github.com/hariharansubburaj20-bot/DevSkipper/releases/download/v$Version"
[IO.Directory]::CreateDirectory($root) | Out-Null
$stage = Join-Path $root ([Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $stage | Out-Null
try {
    foreach ($asset in @('SHA256SUMS',$zip)) {
        $output = Join-Path $stage $asset
        if ($AssetDirectory) {
            Copy-Item -LiteralPath (Join-Path $AssetDirectory $asset) -Destination $output
        } else {
            Invoke-WebRequest -UseBasicParsing -Uri "$base/$asset" -OutFile $output
        }
    }
    $archive = Join-Path $stage $zip
    $hash = (Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash.ToLowerInvariant()
    if ((Get-Content -LiteralPath (Join-Path $stage 'SHA256SUMS')) -cnotcontains "$hash  $zip") {
        throw 'SHA-256 mismatch. Nothing installed.'
    }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $unpacked = Join-Path $stage 'unpacked'
    [IO.Compression.ZipFile]::ExtractToDirectory($archive,$unpacked)
    $check = & (Join-Path $unpacked 'DevSkipper\DevSkipper.exe') --version
    if ($LASTEXITCODE -or $check -cne "DevSkipper $Version") { throw 'Unexpected CLI version.' }
    # Windows may hold the launcher briefly after the version check exits.
    for ($attempt = 0; ; $attempt++) {
        try {
            [IO.Directory]::Move($unpacked,$dest)
            break
        } catch [UnauthorizedAccessException], [IO.IOException] {
            if ($attempt -ge 5 -or (Test-Path -LiteralPath $dest)) { throw }
            Start-Sleep -Milliseconds (150 * ($attempt + 1))
        }
    }
} finally {
    $checked = (Resolve-Path -LiteralPath $stage).ProviderPath
    if ([IO.Path]::GetDirectoryName($checked) -eq $root.TrimEnd('\') -and
        [IO.Path]::GetFileName($checked) -match '^[0-9a-f]{32}$') {
        Remove-Item -LiteralPath $checked -Recurse -Force
    }
}
$bin = Join-Path $dest 'DevSkipper'
if ($AddToPath) {
    $old = [Environment]::GetEnvironmentVariable('Path','User')
    if (($old -split ';') -notcontains $bin) {
        [Environment]::SetEnvironmentVariable('Path',("$bin;$old").TrimEnd(';'),'User')
    }
    $env:Path = "$bin;$env:Path"
    Write-Host 'Open a new terminal and run devskipper --version.'
}
Write-Host "Installed $bin\DevSkipper.exe"
