param(
    [string] $Jdk = $env:JAVA_HOME,
    [string] $ExpectedTag,
    [string] $OutputDirectory
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$root = Split-Path -Parent $PSScriptRoot
if (-not $Jdk -or -not (Test-Path -LiteralPath "$Jdk\bin\jpackage.exe")) {
    throw 'Set JAVA_HOME or use -Jdk with the path to a JDK 21 installation.'
}
$env:JAVA_HOME = $Jdk
$env:Path = "$Jdk\bin;$env:Path"
Push-Location $root
try {
    $version = ([xml](Get-Content -Raw -LiteralPath pom.xml)).project.version
    if ($version -notmatch '^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$') {
        throw 'Use a release version like 0.1.1 in the root pom.xml.'
    }
    $tag = "v$version"
    if ($ExpectedTag -and $ExpectedTag -cne $tag) { throw "Tag $ExpectedTag does not match $tag in pom.xml." }
    $changes = Get-Content -Raw -Encoding UTF8 -LiteralPath CHANGELOG.md
    $section = [regex]::Match($changes, "(?ms)^## $([regex]::Escape($version)) - \d{4}-\d{2}-\d{2}\s+(.+?)(?=^## |\z)")
    if (!$section.Success -or !$section.Groups[1].Value.Trim()) { throw "Missing release notes for $version." }
    if (!$OutputDirectory) { $OutputDirectory = "dist\$tag" }
    $dist = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputDirectory)
    if (Test-Path -LiteralPath $dist) { throw "Output already exists. Use -OutputDirectory with a new path." }

    & .\mvnw.cmd -B -ntp clean verify
    if ($LASTEXITCODE -ne 0) { throw 'Tests or packaging failed.' }
    $jarVersion = & "$Jdk\bin\java.exe" -jar target\devskipper.jar --version
    if ($LASTEXITCODE -ne 0 -or $jarVersion -cne "DevSkipper $version") { throw 'Packaged JAR version mismatch.' }

    $staging = Join-Path $root 'target\windows-package'
    $bundle = Join-Path $staging 'DevSkipper'
    $inputDir = Join-Path $root 'target\windows-input'
    New-Item -ItemType Directory -Path $inputDir -Force | Out-Null
    Copy-Item -LiteralPath 'target\devskipper.jar' -Destination $inputDir
    & "$Jdk\bin\jpackage.exe" --type app-image --name DevSkipper --app-version $version --win-console --input $inputDir --dest $staging --main-jar devskipper.jar --main-class dev.devskipper.DevSkipper --add-modules 'java.base,java.compiler,java.desktop,java.naming,java.net.http,java.security.jgss,java.sql,jdk.unsupported,jdk.crypto.ec,jdk.zipfs'
    if ($LASTEXITCODE -ne 0) { throw 'jpackage failed.' }
    Copy-Item -LiteralPath README.md, LICENSE, CHANGELOG.md, SECURITY.md -Destination $bundle
    Copy-Item -LiteralPath 'scripts\Try DevSkipper.cmd' -Destination $bundle
    New-Item -ItemType Directory -Path "$bundle\examples\trading\trade-service" -Force | Out-Null
    Copy-Item -LiteralPath 'examples\trading\compose.yaml','examples\trading\devskipper.yaml' -Destination "$bundle\examples\trading"
    foreach ($file in @('pom.xml','Dockerfile','.dockerignore','src')) {
        Copy-Item -LiteralPath "examples\trading\trade-service\$file" -Destination "$bundle\examples\trading\trade-service" -Recurse
    }
    $exeVersion = & "$bundle\DevSkipper.exe" --version
    if ($LASTEXITCODE -ne 0 -or $exeVersion -cne "DevSkipper $version") { throw 'Windows version mismatch.' }
    & "$bundle\DevSkipper.exe" -C "$bundle\examples\trading" plan trade-service
    if ($LASTEXITCODE -ne 0) { throw 'Packaged application failed its offline smoke test.' }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    New-Item -ItemType Directory -Path $dist | Out-Null
    $zip = "$dist\DevSkipper-$version-windows-x64.zip"
    $jar = "$dist\devskipper-$version.jar"
    [System.IO.Compression.ZipFile]::CreateFromDirectory($bundle, $zip,
        [System.IO.Compression.CompressionLevel]::Optimal, $true)
    Copy-Item -LiteralPath 'target\devskipper.jar' -Destination $jar
    $digests = foreach ($asset in @($jar,$zip)) {
        $hash = (Get-FileHash -LiteralPath $asset -Algorithm SHA256).Hash.ToLowerInvariant()
        "$hash  $([System.IO.Path]::GetFileName($asset))"
    }
    [System.IO.File]::WriteAllText("$dist\SHA256SUMS", ($digests -join [char]10) + [char]10)
    [System.IO.File]::WriteAllText("$dist\release-notes.md", $section.Groups[1].Value.Trim())
    $testRoot = Join-Path $staging 'test install'
    & "$PSScriptRoot\install.ps1" -Version $version -AssetDirectory $dist -InstallRoot $testRoot
    $installed = Join-Path $testRoot "$version\DevSkipper"
    $preview = & "$installed\DevSkipper.exe" -C "$installed\examples\trading" sync --offline --dry-run
    if ($LASTEXITCODE -or ($preview | ConvertFrom-Json).services.Count -ne 3) { throw 'Installed sync preview failed.' }
    $report = & "$installed\DevSkipper.exe" -C "$installed\examples\trading" doctor --offline --json
    if ($LASTEXITCODE -or ($report | ConvertFrom-Json).schema -ne 'devskipper.doctor.v1') { throw 'Installed doctor failed.' }
    & "$installed\DevSkipper.exe" -C "$installed\examples\trading" setup --dry-run
    if ($LASTEXITCODE) { throw 'Setup preview failed.' }
    Write-Host "Ready in $dist"
} finally {
    Pop-Location
}
