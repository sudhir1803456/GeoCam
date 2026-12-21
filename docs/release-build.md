# Building a signed release APK with GitHub Actions

The workflow at `.github/workflows/release-apk.yml` manually builds the
optimized, signed `release` variant and uploads the APK as a workflow artifact.
It does not publish to Google Play or create a GitHub Release.

For testing without a signing keystore, use the separate
`.github/workflows/debug-apk.yml` workflow. It builds and uploads the debug APK
and does not require the release signing secrets described below.

## Required signing setup

The workflow requires the same Android signing keystore and credentials that
should identify future updates of this app. The keystore is not stored in the
repository or workflow. Add these four **repository Actions secrets** under
**Settings → Secrets and variables → Actions → New repository secret**:

| Secret | Value |
| --- | --- |
| `RELEASE_KEYSTORE_BASE64` | Base64-encoded contents of the `.jks` or `.keystore` file |
| `RELEASE_STORE_PASSWORD` | Keystore password |
| `RELEASE_KEY_ALIAS` | Alias of the app-signing key in that keystore |
| `RELEASE_KEY_PASSWORD` | Password for the aliased key |

Encode the keystore on a trusted computer. On Linux:

```sh
base64 -w 0 release-keystore.jks
```

On macOS:

```sh
base64 < release-keystore.jks | tr -d '\n'
```

Paste the resulting single-line value into the `RELEASE_KEYSTORE_BASE64`
secret. Do not commit the keystore, passwords, base64 value, or signing
configuration containing credentials.

**Signing key continuity matters:** Android will not install an APK as an
update over an existing installation if it is signed with a different key.
Keep a secure backup of the keystore and use the same one for subsequent app
updates. If the original signing key is unavailable or may have been
compromised, decide on the recovery/rotation plan before distributing a new
APK.

## Run the workflow and download the APK

1. Add the four secrets above to the repository.
2. Open **Actions → Build signed release APK → Run workflow**.
3. Select the branch to build (normally `master`) and start the run.
4. Wait for the run to complete successfully. The workflow verifies the APK
   signature before uploading it.
5. Open that workflow run's **Artifacts** section and download
   `GeoCam-release-apk`. On a phone, extract `GeoCam-release.apk` and install
   it. Android may ask you to allow installs from the app used to open it.

The artifact expires after 14 days. The APK is signed for direct installation
and testing; a Play Store release needs the appropriate Play App Signing and
publishing steps.

## Versioning and security notes

- Increment `versionCode` in `app/build.gradle.kts` for every update intended
  to install over an earlier release. Set `versionName` to the human-readable
  release version.
- `app/build.gradle.kts` reads release-signing values from environment
  variables set by the workflow. Do not reintroduce signing credentials as
  literals in source control.
- The previous Gradle configuration contained signing credentials in source.
  Treat those credentials as exposed: rotate passwords and review whether
  any keystore they protected must be replaced. If an app has already shipped,
  do not replace its signing key without a supported signing-key upgrade plan.
- Release signing values are only supplied to a manually triggered workflow;
  this workflow does not run with signing secrets on untrusted pull requests.
