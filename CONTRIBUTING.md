# Introduction

Thank you for considering contributing to Viaduct! We’re glad you’re here.

Following these guidelines helps to communicate that you respect the time of the developers managing and developing this open source project. In return, they should reciprocate that respect in addressing your issue, assessing changes, and helping you finalize your pull requests.

Viaduct is an open source project, and we love to receive contributions from our community — you! There are many ways to contribute, from writing tutorials or blog posts, improving the documentation, submitting bug reports and feature requests or writing code which can be incorporated into Viaduct itself.

Please use the discussion board for support questions.

# Ground Rules

* Adhere to our [code of conduct](https://airbnb.tech/uncategorized/code-of-conduct/).
* Changes must be adequately documented and tested.
* Pull requests must use our PR template (excluding screenshot section).
* We welcome contributions ranging from tutorials to documentation improvements to bug reports and feature requests. We also welcome contributions to Viaduct itself.
* Major changes should first be discussed with an Issue. Be transparent and get community feedback.
* Pull requests should be as small as possible. Make one change at a time.
* At the same time, “gardening” is welcome. No need to make a separate pull request if you (eg) fix an unrelated typo or clear up a variable name along the way.
* By contributing to this repository, you agree that your contributions will be licensed under the Apache License, Version 2.0 ([LICENSE](LICENSE))

# Your First Contribution

Unsure where to begin contributing to Viaduct? You can start by looking through these beginner and help-wanted issues:

* Beginner issues - issues which should only require a few lines of code and a test or two.
* Help wanted issues - issues which are a bit more involved than beginner issues.
* Both issue lists are sorted by total number of comments. While not perfect, the number of comments is a reasonable proxy for the impact a given change will have.

At this point, you're ready to make your changes! Feel free to ask for help; everyone is a beginner at first.

If a maintainer asks you to "rebase" your PR, they're saying that a lot of code has changed, and that you need to update your branch so it's easier to merge.

# Getting started

1. Create your own fork of the code.
2. Do the changes in your fork.
3. Ensure your change includes tests and that all tests pass.
4. If you like the change and think the project could use it:
    * Be sure you have followed the code style for the project.
    * Note the Viaduct Code of Conduct.
    * Open a pull request against the main Viaduct repository.

# How to report a bug
## Security Disclosures
Any security issues should be submitted directly to the [Airbnb bug bounty program](https://hackerone.com/airbnb). In order to determine whether you are dealing with a security issue, ask yourself these two questions:

* Can I access something that's not mine, or something I shouldn't have access to?
* Can I disable something for other people?

If the answer to either of those two questions are "yes", then you're probably dealing with a security issue. Note that even if you answer "no" to both questions, you may still be dealing with a security issue, so if you're unsure, please direct questions to our bug bounty program.

## Filing an issue

When filing an issue, you will be asked to answer the following questions:

* Who is the bug affecting?
* What is affected by this bug?
* When does this occur?
* Where on the platform does it happen?
* How do we replicate the issue?
* What is the expected behavior?

# How to suggest a feature or enhancement

Start a [discussion](https://github.com/airbnb/viaduct/discussions) on GitHub which describes the feature you would like to see, why you need it, and how it should work. The community will discuss your idea there and reach consensus on a way forward.

# Code review process

The core team looks at Pull Requests on a regular basis in a weekly triage meeting.

After feedback has been given we expect responses within two weeks. After two weeks we may close the pull request if it isn't showing any activity.

## Branch rules

Pushes to `main` are not allowed. All changes must come through pull requests. Release tag creation is also restricted to repository maintainers.

# Community

If you have questions about the contribution process or want to discuss specific issues, please start a [discussion](https://github.com/airbnb/viaduct/discussions) on GitHub.

# Building Locally

## Plugins

To build and publish all Viaduct artifacts to your local Maven repository:

```bash
./gradlew publishToMavenLocal -PpublishMinimal
```

This publishes the runtime libraries and Gradle plugins to your local Maven repository, using the version in `VERSION`. Consumers can resolve them with `mavenLocal()`. Omit `-PpublishMinimal` to include sources, documentation, and their validation.

### Verify the published plugin API

Run the independent API and persistence fixtures against a fresh repository to avoid resolving artifacts left by earlier builds:

```bash
repository="$(mktemp -d)"
./gradlew publishToMavenLocal -PpublishMinimal -Dmaven.repo.local="$repository"
python3 .github/scripts/check_plugin_api_consumers.py "$repository" --no-daemon
```

The check copies the same fixtures used by the source build into standalone consumers. They resolve Viaduct exclusively from the supplied repository and run with isolated projects. They cover independent executors, supplemental code generation, application-only manifests, packaged execution, and invalid manifest/schema diagnostics. Logs and fixture copies are retained on failure; remove the temporary Maven repository when finished. See the [plugin contract inventory](gradle-plugins/impldocs/plugin-design.md#plugin-contract-checks).

## Binary compatibility validation (BCV)

Viaduct uses the Kotlin Binary Compatibility Validator Gradle plugin (`org.jetbrains.kotlinx.binary-compatibility-validator`) to track and enforce the public binary API of selected modules.

BCV works by generating and checking `.api` signature files for modules that apply the BCV convention plugin `id("conventions.bcv-api")`, like `:tenant:api` and `:service:api`.

Developers should amend those `.api` files when making intentional executing :

```bash
./gradlew runApiDump
```

## Tests

Run tests with:

```bash
./gradlew check
```

## Static analysis

Viaduct uses parallel static-analysis stacks for Kotlin and Java:

| Language | Formatting | Bug detection | Nullability |
| --- | --- | --- | --- |
| Kotlin | ktlint | detekt | Kotlin type system |
| Java | Google Java Format 1.26.0 | Error Prone | JSpecify annotations enforced by NullAway |

Run the formatting and standalone analysis tasks with:

```bash
./gradlew ktlintCheck detekt spotlessCheck
```

Error Prone and NullAway run as part of Java compilation, including `./gradlew check`, and Java
compiler and Error Prone warnings fail compilation. Java packages opt in to NullAway by applying
JSpecify's `@NullMarked`; use `@Nullable` for exceptions within a null-marked scope.

### Demo Apps

Demo apps are standalone Gradle builds, not part of the root composite. `./gradlew check` runs all of them sequentially against published artifacts via the `demoappsStandaloneTest` task. To iterate on a single demo app, see `demoapps/AGENTS.md`.

# Release Process

Releases are listed [here](https://github.com/airbnb/viaduct/releases).

## Who is responsible for a release?

Releases are performed by maintainers according to the [release runbook](.github/impldocs/release-runbook.md). The release process requires permissions only held by maintainers. If you are an external contributor and would like to help with a release, please reach out to the core team via a GitHub discussion.

## Versioning

Viaduct adheres to [Semantic Versioning](https://semver.org/).

## Cadence

Until we release Viaduct 1.0, we are releasing a new minor version on a roughly weekly basis.

## Release Artifacts

Release artifacts are published to the Gradle Plugin Portal and Maven Central.

### Maven Central

Runtime libraries are published to Maven Central. Artifacts are grouped under the [`com.airbnb.viaduct`](https://central.sonatype.com/namespace/com.airbnb.viaduct) group ID.

### Gradle Plugin Portal

* [settings-gradle-plugin](https://plugins.gradle.org/plugin/com.airbnb.viaduct.settings-gradle-plugin)
* [kotlinapi](https://plugins.gradle.org/plugin/com.airbnb.viaduct.kotlinapi)
* [javaapi](https://plugins.gradle.org/plugin/com.airbnb.viaduct.javaapi)
* [module-kotlin-gradle-plugin](https://plugins.gradle.org/plugin/com.airbnb.viaduct.module-kotlin-gradle-plugin)
* [module-java-gradle-plugin](https://plugins.gradle.org/plugin/com.airbnb.viaduct.module-java-gradle-plugin)

# Runbook

This section covers administration of the infrastructure used by the Viaduct OSS project.

## Github

Administration is handled by Airbnb's open source committee.

### CI

We use Github Actions to run Viaduct's public [CI jobs](https://github.com/airbnb/viaduct/actions).

## Gradle Plugin Portal

Plugins are published via the `viaduct-maintainers` account owned by Airbnb. https://plugins.gradle.org/u/viaduct-maintainers

## Maven Central/Sonatype

Access to Airbnb's Sonatype namespace is controlled via Airbnb's Github organization. Only members of the Airbnb Github organization can access the namespace.

## Copybara

Viaduct has dual homes: Github and Airbnb's internal monorepo. We use [Copybara](https://github.com/google/copybara) to sync changes between the two source trees. Copybara runs on internal Airbnb infrastructure and is not accessible to outside contributors.
