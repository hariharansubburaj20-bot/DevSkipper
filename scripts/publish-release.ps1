# Run in GitHub Actions after package-windows.ps1 has verified the Maven version.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$PSNativeCommandUseErrorActionPreference = $true
$tag = $env:GITHUB_REF_NAME
$repo = $env:GITHUB_REPOSITORY
if ($env:GITHUB_REF_TYPE -cne 'tag' -or $tag -cnotmatch '^v([0-9]+\.[0-9]+\.[0-9]+)(-verify)?$') {
    throw 'Expected a version tag, optionally suffixed with -verify.'
}
$version = $Matches[1]
$preview = $tag.EndsWith('-verify')
$dir = "dist/v$version"
$artifacts = @("devskipper-$version.jar", "DevSkipper-$version-windows-x64.zip", 'SHA256SUMS')
$paths = @($artifacts | ForEach-Object { Join-Path $dir $_ })
$expected = @{}
foreach ($file in $artifacts) {
    $hash = (Get-FileHash -LiteralPath "$dir/$file" -Algorithm SHA256).Hash.ToLowerInvariant()
    $expected[$file] = "sha256:$hash"
    if ($file -ne 'SHA256SUMS' -and (Get-Content -LiteralPath "$dir/SHA256SUMS") -cnotcontains "$hash  $file") {
        throw "Incorrect local checksum for $file"
    }
}

function Assert-TagCommit {
    $commit = gh api "repos/$repo/commits/$tag" --jq '.sha'
    if ($commit -cne (git rev-parse HEAD)) { throw 'The remote tag changed during the build.' }
}

Assert-TagCommit
# A temporary draft keeps partial uploads out of public downloads.
gh release create $tag --repo $repo --verify-tag --draft --title "DevSkipper $tag" --notes-file "$dir/release-notes.md" @paths
$releases = gh api "repos/$repo/releases?per_page=100" | ConvertFrom-Json
$draft = @($releases | Where-Object { $_.tag_name -ceq $tag -and $_.draft })
if ($draft.Count -ne 1 -or $draft[0].assets.Count -ne $artifacts.Count) {
    throw 'Expected one draft with exactly three assets.'
}
foreach ($asset in $draft[0].assets) {
    if (!$expected.ContainsKey($asset.name) -or $asset.state -ne 'uploaded' -or $asset.digest -cne $expected[$asset.name]) {
        throw "GitHub asset verification failed for $($asset.name). The release remains a draft."
    }
    Write-Host "Verified $($asset.name)"
}
if ($preview) {
    Write-Host "Rehearsal complete for $tag. Leaving the release unpublished."
    return
}
Assert-TagCommit
gh release edit $tag --repo $repo --draft=false
gh release view $tag --repo $repo --json url --jq '.url'
