# Releasing DevSkipper

## Publish a prepared patch

Once the root `pom.xml`, [changelog](CHANGELOG.md) and local tag agree, publish the prepared version with one command. For 0.1.1, run the following from the release checkout.

```sh
git push origin v0.1.1
```

A stable version tag is approval to **publish publicly**. [Release CLI](https://github.com/hariharansubburaj20-bot/DevSkipper/actions/workflows/release.yml) runs the Linux tests with Docker, validates the version and release notes, builds the Windows ZIP and JAR and checks the uploaded files against their SHA-256 digests. An intermediate draft is published automatically when verification succeeds.

## Prepare the next version

Use a patch for compatible fixes and a minor version for new functionality. During 0.x, document breaking changes and migration steps in a minor release.

1. Merge the fixes and tests into `main`. Update the top-level Maven version and add a dated heading such as `## 0.1.2 - 2026-12-20` under **Unreleased** with nonempty notes. Leave the example project version alone.
2. Push the changes to `main` first. Wait for **Verify CLI** to pass. Push one release tag separately so GitHub has the workflow on the default branch before it receives the tag.
3. Check the intended commit, create an annotated tag if needed, and push just that tag. Replace the sample version with the prepared version.

```sh
git switch main
git pull --ff-only
git status --short
git log -1 --oneline
git tag -a v0.1.2 -m "DevSkipper 0.1.2"
git push origin v0.1.2
```

Use your authenticated Git client. Pushes made using another workflow's default `GITHUB_TOKEN` generally do not trigger new workflow runs. See [GitHub's trigger rules](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/trigger-a-workflow).

## Rehearsal and recovery

- To test the same build and upload without publishing, push a matching tag ending in `-verify`, for example `v0.1.2-verify`. The tag is public. The draft remains unpublished. Remove the rehearsal draft and its temporary tag after review.
- If a stable push has no run, use `gh workflow run release.yml --ref v0.1.2` with the actual existing tag. This runs the same publishing path. Selecting a branch skips release jobs.
- If a job fails, inspect the logs and the draft. Remove only a failed, unpublished draft before retrying. Keep its Git tag intact. A published release is never overwritten by this script. Use a new patch for corrections.
- For a local Windows build, run `.\scripts\package-windows.ps1 -Jdk $env:JAVA_HOME` in a clean checkout. Use `-OutputDirectory` with a new path for repeat builds. Verify downloaded files with `sha256sum -c SHA256SUMS` or PowerShell's `Get-FileHash -Algorithm SHA256`.
