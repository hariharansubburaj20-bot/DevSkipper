# Exercise the publishing decision with a fake GitHub CLI and tiny local files.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$work = Join-Path $PSScriptRoot "../target/publish-test-$([guid]::NewGuid())"
$payload = 'dist/v1.2.3'
$report = [System.Collections.Generic.List[string]]::new()
$env:GITHUB_REPOSITORY = 'testing/example'
$env:GITHUB_REF_TYPE = 'tag'

function Invoke-TestGitHub {
    $command = $args -join ' '
    if ($command -like 'api */commits/*') { return (git rev-parse HEAD) }
    if ($command -like 'release create *' -and $args -contains '--draft' -and $args -contains '--verify-tag') {
        $report.Add('draft')
        return
    }
    if ($command -like 'api */releases?per_page=*') {
        $assets = foreach ($file in Get-ChildItem -LiteralPath $payload -File) {
            $hash = (Get-FileHash -LiteralPath $file.FullName).Hash.ToLowerInvariant()
            @{ name = $file.Name; state = 'uploaded'; digest = "sha256:$hash" }
        }
        if ($badDigest) { $assets[0].digest = 'sha256:incorrect' }
        return ConvertTo-Json -Depth 5 -InputObject @(@{ tag_name = $env:GITHUB_REF_NAME; draft = $true; assets = $assets })
    }
    if ($command -like 'release edit *' -and $args -contains '--draft=false') {
        $report.Add('publish')
        return
    }
    if ($command -like 'release view *') { return }
    throw "Unexpected GitHub command $command"
}

Set-Alias -Scope Local -Name gh -Value Invoke-TestGitHub
New-Item -ItemType Directory -Path $work | Out-Null
Push-Location $work
try {
    New-Item -ItemType Directory -Path $payload | Out-Null
    foreach ($name in @('devskipper-1.2.3.jar', 'DevSkipper-1.2.3-windows-x64.zip')) {
        Set-Content -LiteralPath "$payload/$name" -Value $name
        $hash = (Get-FileHash -LiteralPath "$payload/$name").Hash.ToLowerInvariant()
        Add-Content -LiteralPath "$payload/SHA256SUMS" -Value "$hash  $name"
    }
    $badDigest = $false
    $env:GITHUB_REF_NAME = 'v1.2.3-verify'
    & "$PSScriptRoot/publish-release.ps1"
    if (($report -join ',') -ne 'draft') { throw 'A rehearsal must stop at a draft' }

    $report.Clear()
    $env:GITHUB_REF_NAME = 'v1.2.3'
    & "$PSScriptRoot/publish-release.ps1"
    if (($report -join ',') -ne 'draft,publish') { throw 'A verified stable release must publish' }

    $report.Clear()
    $badDigest = $true
    try {
        & "$PSScriptRoot/publish-release.ps1"
        throw 'An invalid digest was accepted'
    } catch {
        if ($_.Exception.Message -notlike 'GitHub asset verification failed*') { throw }
    }
    if (($report -join ',') -ne 'draft') { throw 'A failed check must leave the release unpublished' }
    Write-Host 'Publishing checks passed.'
} finally {
    Pop-Location
}
