# Releasing

How to publish a new version of Boundary for Database Tools. The workflow files are the source of truth:
`.github/workflows/build.yml` and `.github/workflows/release.yml`.

## Configure the publishing repository

Only `homeruntech/boundary-jetbrains-plugin` should publish. The Marketplace entry is
[`com.homeruntech.boundary`, ID 37486](https://plugins.jetbrains.com/plugin/37486-boundary-for-database-tools),
vendor Homerun Technologies. Version 1.0.0 was uploaded manually on 2026-12-18. Do not upload it again.

1. Protect `main` and `v*` tags. Require review of changes to Gradle, the wrapper, workflows and release
   scripts. Set the default workflow token to read-only and disable workflow approval of pull requests.
   Enable private vulnerability reporting before sharing the repository.
2. Create a GitHub Actions environment named `release` with deployment rules for the `main` branch and
   `v*` tags. Set required reviewers and restrict bypass. GitHub Team supports required reviewers on
   [public repositories](https://docs.github.com/en/actions/reference/workflows-and-actions/deployments-and-environments).
   Verify the rules before adding credentials. Workflow YAML alone does not configure these protections.
3. Restore `CERTIFICATE_CHAIN`, `PRIVATE_KEY` and `PRIVATE_KEY_PASSWORD` from the vendor's secure store as
   **environment secrets**. Use the original PEM files with their line breaks intact. Do not store copies as
   repository secrets. The sign job uses only these three values.
4. To test signing alone, dispatch **Release** on `main` and review the candidate. Stop before publishing
   a GitHub release. Signing does not require the Marketplace token.
5. When ready for Marketplace updates, set the `PUBLISH_TOKEN` environment secret and the repository
   variable `MARKETPLACE_FIRST_UPLOAD_DONE=true`. Only the upload step receives the token. Leave the
   variable unset to attach the reviewed ZIP to GitHub without uploading to Marketplace.

The [Hidden listing and hidden updates](https://plugins.jetbrains.com/docs/marketplace/hidden-plugin.html)
are separate controls. The listing is accessible by direct link. **Publish Plugin** permanently unhides it;
it is not part of the release procedure. Gradle submits updates without an additional version-level hold.

## Release a version

1. **Prepare a release pull request against main.**
   - Set `version` in `gradle.properties` (semantic versioning; Marketplace rejects a version it already has).
   - Move the entries under `## [Unreleased]` in `CHANGELOG.md` into `## [<version>] - <date>`. The plugin's
     change notes and the GitHub release draft come from this file.
   - Merge the pull request. Avoid further merges until the Build for that commit has finished:
     `build.yml` cancels a running build when a newer push arrives, and the release refuses a commit without a
     successful main Build. Commits that change only Markdown or `docs/` do not start a Build.
2. **Wait for the Build** on main to finish green (about 20–25 minutes: tests on three operating systems and the
   Plugin Verifier for IntelliJ IDEA, Rider, DataGrip and GoLand). It also creates or refreshes the release draft
   `v<version>`.
3. **Sign a candidate.** Actions → Release → Run workflow on `main`, with the version without a leading `v`.
   After the Build check, review the commit before approving the `release` environment. The job signs the plugin,
   checks the version inside the ZIP and uploads the signed ZIP as an artifact named by its SHA-256. The run
   summary shows two lines: `Candidate run: …` and `SHA-256: …`.
4. **Review the candidate.** Download the artifact (`gh run download <run id>`), check its SHA-256, and install
   it from disk in an IDE (Settings | Plugins | ⚙ | Install Plugin from Disk) for a short manual check.
5. **Publish the GitHub release.** Edit the draft `v<version>`, add the two lines from the run summary at the end
   of the notes, each on its own line. Confirm the draft targets the candidate commit, then publish it.
   Approve the `release` environment for the tag after checking the commit and candidate run. The release job
   downloads that exact artifact, checks its SHA-256, tag commit and version, attaches the ZIP to the release
   and uploads it to Marketplace if enabled.
6. **Check Marketplace.** Check Versions for the new submission. JetBrains reviews each update and
   [does not guarantee a review deadline](https://plugins.jetbrains.com/docs/marketplace/jetbrains-marketplace-approval-guidelines.html).
   After approval, test installation from the direct link and updating from the previous version.

Publish the release before the candidate artifact expires (the repository's artifact retention). If it has
expired, run step 3 again; nothing is rebuilt from the tag.

## Before each release

- **Rider versions for the verifier.** Rider cannot be selected automatically, so `verifierRiderVersions` in
  `gradle.properties` lists them by hand. Keep the latest release of every supported major version there and add
  a new major version when Rider ships it.
- **Supported IDE range.** The plugin builds against `intellijIdea(...)` in `build.gradle.kts` and declares
  `sinceBuild` there. Raise both together when dropping an old major version.
- **Verifier warnings.** Marketplace and the Build report usages of experimental, deprecated and
  scheduled-for-removal API. The Database Tools authentication API is experimental as a whole (ADR 0004), and
  most deprecated usages are methods the Kotlin compiler generates for platform interfaces. New usages in our own
   code should be avoided. Check each verifier report and the failure levels of the pinned Gradle plugin.
- Dependabot opens weekly pull requests for Gradle plugins, dependencies and GitHub Actions. It does not update
  the IntelliJ Platform target or `verifierRiderVersions`, and it skips Kotlin minor or major versions and
  `kotlinx-serialization-json`: both must match what the oldest supported IDE bundles, so raise them only together
  with `sinceBuild`.

## Renew the signing certificate

Renew the original certificate before **2027-12-18**. Follow the
[JetBrains signing guide](https://plugins.jetbrains.com/docs/intellij/plugin-signing.html).
Do not include a personal email address in the certificate: it ships inside every signed ZIP. Back up the
signing material in the vendor's secure store and verify recovery before removing local files. Update the
three signing secrets in `release`, then test signing and verify the candidate before distributing it.
