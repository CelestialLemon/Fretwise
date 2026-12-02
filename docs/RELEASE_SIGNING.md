# Fretwise release signing

Use one Fretwise-specific PKCS#12 keystore for every Android release. Keep a backup of the keystore outside Git and the password in Bitwarden. The password alone cannot recover a lost key. Do not put either in chat, shell arguments, or workflow logs.

## One-time setup

1. Review and merge the release workflow to `main`. On a trusted Mac or Linux computer, sign into GitHub CLI with admin access to the repository.
2. Generate a strong, unique **Fretwise signing password** in Bitwarden. This is not your Bitwarden login password.
3. From the checkout, run `bash scripts/setup-release-signing.sh`. It prepares a `release` Actions environment restricted to the exact `main` branch, then prompts for the signing password without echoing it. To use an existing compatible Fretwise keystore, pass its path as the first argument. It must contain the alias `fretwise`, use PKCS#12, and use the same password for the store and private key.
4. When prompted, back up the encrypted keystore to another storage location you control and save the password in Bitwarden. Confirm the backup in the terminal. The script uploads the signing credentials directly to Actions environment secrets and records the public certificate's SHA-256 fingerprint. If an upload is interrupted, retry with the same keystore and password. Never generate a replacement key just to retry.

Only trusted code should be accepted on `main`. GitHub's environment restriction limits which branch can receive signing secrets; it doesn't make unreviewed code on that branch safe. Keep workflows that use the release environment limited to trusted release jobs.

## Build and verify

In GitHub Actions, open **Fretwise release**, select **Run workflow** on `main`, and enter an Android version code higher than the last build you installed or distributed. Start at **2** if the installed build uses version code 1. The workflow tests the app, builds an unsigned release, signs it, and verifies the certificate against the recorded fingerprint.

Fretwise is a public repository. A default run verifies signing without publishing an APK. Enable **Upload the signed APK** only if you're comfortable making it downloadable by signed-in GitHub users with read access. The artifact is retained for seven days. For a private APK, build on a trusted machine and sign it locally with your backed-up keystore using Android's `apksigner`; do not move the private key to the cloud computer for convenience.

Locally, `./gradlew assembleRelease -PfretwiseVersionCode=2` creates an **unsigned** APK. For development, `./gradlew assembleDebug` still uses the machine's debug key. Android won't normally install a release signed with a new key over a copy signed with an old debug key. If you already have practice history in a debug install, export it from **Practice → ⋮ → Export** and confirm the backup before switching.

See [Android app signing](https://developer.android.com/studio/publish/app-signing) and [GitHub Actions environments](https://docs.github.com/en/actions/concepts/workflows-and-actions/deployment-environments).
