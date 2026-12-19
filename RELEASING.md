# Releasing the CLI

Use [semantic versioning](https://semver.org/). Publish backward-compatible fixes as patch versions, such as 0.1.1 after 0.1.0. For new features use a minor release. While the CLI is below 1.0, document breaking changes in a minor release and explain how to migrate.

The root Maven project version is the source of truth for the executable, JAR and archive names. The Spring Boot example has its own independent version.

## Prepare a patch

1. Merge fixes and tests into `main`. Record each change under **Unreleased** in `CHANGELOG.md`.
2. On a release branch, update only the top-level `<version>` in the root `pom.xml`. Insert a new heading like `## 0.1.1 - YYYY-MM-DD` below **Unreleased** and above the patch notes. Keep the Unreleased section for the next change.
3. Run `./mvnw clean verify` or `.\mvnw.cmd clean verify`. Merge the release changes after the checks pass.
4. On a clean, up-to-date `main`, confirm the changeset. Replace the example version below with the one in the POM.

```sh
git switch main
git pull --ff-only
git status --short
git log --oneline v0.1.0..HEAD
git tag -a v0.1.1 -m "DevSkipper 0.1.1"
git push origin v0.1.1
```

## Verify and publish

Pushing a version tag runs Linux tests including Docker, checks the tag against Maven, builds on Windows and creates a draft GitHub release. Check the release notes and attachments, download the build and verify the checksums before publishing the draft. GitHub also offers source snapshots for the tag.

For a local Windows build, run `.\scripts\package-windows.ps1 -Jdk $env:JAVA_HOME` in a clean checkout. The output is under `dist/v<VERSION>/`. Supply `-OutputDirectory` with a new directory to repeat a build without overwriting an existing one. To check downloaded files from their directory, use `sha256sum -c SHA256SUMS` or compare `Get-FileHash -Algorithm SHA256` with the corresponding line in `SHA256SUMS`.

If a published release has a defect, advise users to return to the last working version and publish a new patch. Keep existing release tags unchanged.
