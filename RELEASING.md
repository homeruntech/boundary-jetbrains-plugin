# Releasing

How to publish a new version of Boundary for Database Tools. The workflow files are the source of truth:
`.github/workflows/build.yml` and `.github/workflows/release.yml`.

## What is in place

- JetBrains Marketplace: plugin `com.homeruntech.boundary`, Marketplace id 37486, vendor Homerun Technologies.
  The plugin is **Hidden**: it is not listed in Marketplace or IDE search. Do not press "Publish Plugin" on the
  Marketplace page; unhiding cannot be undone.
- Repository secrets: `CERTIFICATE_CHAIN`, `PRIVATE_KEY`, `PRIVATE_KEY_PASSWORD` (plugin signing) and
  `PUBLISH_TOKEN` (Marketplace upload). The key files and the pass phrase are kept in the company vault.
- Repository variable `MARKETPLACE_FIRST_UPLOAD_DONE=true`: the release job uploads to Marketplace.
- 1.0.0 was the manual first upload (2026-12-18). Every later version goes through the steps below.

## Release a version

1. **Prepare the change on main.**
   - Set `version` in `gradle.properties` (semantic versioning; Marketplace rejects a version it already has).
   - Move the entries under `## [Unreleased]` in `CHANGELOG.md` into `## [<version>] - <date>`. The plugin's
     change notes and the GitHub release draft come from this file.
   - Push to main. Then **push nothing else to main until the Build run for that commit has finished**:
     `build.yml` cancels a running build when a newer push arrives, and the release refuses a commit without a
     successful main Build. Commits that change only Markdown or `docs/` do not start a Build.
2. **Wait for the Build** on main to finish green (about 20–25 minutes: tests on three operating systems and the
   Plugin Verifier for IntelliJ IDEA, Rider, DataGrip and GoLand). It also creates or refreshes the release draft
   `v<version>`.
3. **Sign a candidate.** Actions → Release → Run workflow on `main`, with the version without a leading `v`:
   `gh workflow run release.yml --ref main -f version=<version>`. The job checks the Build, signs the plugin,
   checks the version inside the ZIP and uploads the signed ZIP as an artifact named by its SHA-256. The run
   summary shows two lines: `Candidate run: …` and `SHA-256: …`.
4. **Review the candidate.** Download the artifact (`gh run download <run id>`), check its SHA-256, and install
   it from disk in an IDE (Settings | Plugins | ⚙ | Install Plugin from Disk) for a short manual check.
5. **Publish the GitHub release.** Edit the draft `v<version>`, add the two lines from the run summary at the end
   of the notes, each on its own line, and publish it. The release job downloads that exact artifact, checks its
   SHA-256, tag commit and version, attaches the ZIP to the release and uploads it to Marketplace.
6. **Check Marketplace.** The new version appears under Versions as "Under review"; JetBrains moderates every
   update (up to two business days). The plugin stays Hidden.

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
  code should be avoided; the Build fails only on compatibility problems and internal API use.
- Dependabot opens weekly pull requests for Gradle plugins, dependencies and GitHub Actions. It does not update
  the IntelliJ Platform target or `verifierRiderVersions`, and it skips Kotlin minor or major versions and
  `kotlinx-serialization-json`: both must match what the oldest supported IDE bundles, so raise them only together
  with `sinceBuild`.

## Renew the signing certificate

The certificate in `CERTIFICATE_CHAIN` expires on **2027-12-18**. Renew it before then:

```powershell
mkdir ~\boundary-signing; cd ~\boundary-signing
openssl genpkey -aes-256-cbc -algorithm RSA -out private_encrypted.pem -pkeyopt rsa_keygen_bits:4096
openssl rsa -in private_encrypted.pem -out private.pem
openssl req -key private.pem -new -x509 -days 365 -out chain.crt -subj "/C=TR/L=Istanbul/O=homeruntech/OU=Engineering/CN=homeruntech"

$R = "homeruntech/boundary-jetbrains-plugin"
Get-Content -Raw chain.crt   | gh secret set CERTIFICATE_CHAIN -R $R
Get-Content -Raw private.pem | gh secret set PRIVATE_KEY -R $R
gh secret set PRIVATE_KEY_PASSWORD -R $R
```

Store the three files and the pass phrase in the company vault, check that they are there, and only then delete
the folder. Do not put a personal e-mail address in the certificate: it ships inside every signed ZIP.
