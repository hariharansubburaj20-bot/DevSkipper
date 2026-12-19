# Contributing to DevSkipper

The CLI helps developers understand and run a local Compose project. Keep offline discovery usable without Docker or a network connection.

## Before making a change

For a bug, include your operating system, DevSkipper version, command, expected result and a minimal Compose example with made-up values. Remove credentials, company names, internal URLs and private paths. See [SECURITY.md](SECURITY.md) for vulnerabilities.

For larger features, describe the developer workflow in an issue first. Keep any hosted services and their credentials in separate repositories.

## Local checks

1. Install JDK 21 and set `JAVA_HOME`.
2. Create a short-lived branch from `main` and add a regression test for the behavior you change.
3. Run `./mvnw clean verify` on Linux or macOS, or `.\mvnw.cmd clean verify` on Windows.
4. For lifecycle changes, run the test suite with `DEVSKIPPER_DOCKER_TEST=1` and a local Docker Engine. This creates and removes a disposable Compose project.
5. Check `java -jar target/devskipper.jar -C examples/trading plan trade-service`.
6. Add a user-facing note under **Unreleased** in [CHANGELOG.md](CHANGELOG.md). Leave the release version to the maintainer.

Open a pull request describing the problem, what changed and how you tested it. Include only code and examples that you have permission to share under the [MIT license](LICENSE).
