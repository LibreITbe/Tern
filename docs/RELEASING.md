# Releasing Tern

Releases are built by GitHub Actions (`.github/workflows/release.yml`) when you push a
tag `v*` to **LibreITbe/Tern**. The workflow builds:

| Platform | Files | Updates itself? |
|---|---|---|
| Linux | `Tern_<v>_amd64.AppImage`, `Tern_<v>_amd64.deb`, `Tern-<v>-1.x86_64.rpm` | yes (AppImage replaces itself; .deb/.rpm install with the administrator password) |
| Linux | `Tern_<v>_x86_64.flatpak` | no: Flatpak updates it (Tern doesn't check) |
| Windows | `Tern_<v>_x64-setup.exe` (per user, no admin rights) and `Tern_<v>_x64_en-US.msi` (per machine, for IT deployment), both signed with the SSL.com eSigner certificate | yes (each install updates with its own installer type: `latest.json` has `windows-x86_64-nsis` and `windows-x86_64-msi` entries) |

It creates a **draft** release with all files, their updater signatures (`*.sig`) and
`latest.json`. Nothing reaches users until you publish the draft: the in-app updater reads
`https://github.com/LibreITbe/Tern/releases/latest/download/latest.json`, which only
points at the newest *published* (non-prerelease) release.

## 1. One-time setup: GitHub secrets

In the repository: **Settings › Secrets and variables › Actions › New repository secret**.
Create these six:

| Secret | What to put in it | Where it comes from |
|---|---|---|
| `TAURI_SIGNING_PRIVATE_KEY` | the **contents** of `~/.tauri/tern-updater.key` | generated on your computer (see below) |
| `TAURI_SIGNING_PRIVATE_KEY_PASSWORD` | the key's password | your password manager |
| `ES_USERNAME` | your SSL.com account user name | the account that owns the code signing certificate |
| `ES_PASSWORD` | that account's password | same |
| `ES_CREDENTIAL_ID` | the eSigner credential id of the certificate | SSL.com portal (below); can be left out if the account has only one eSigner certificate |
| `ES_TOTP_SECRET` | the eSigner TOTP "secret code" | SSL.com portal (below) |

### The updater key (`TAURI_SIGNING_PRIVATE_KEY*`)

Updates are signed with a minisign key; Tern only installs an update whose signature
matches the public key built into it (`plugins.updater.pubkey` in
`src-tauri/tauri.conf.json`). The key pair was generated with
`cargo tauri signer generate` into your home folder, **not** into the repository:

- `~/.tauri/tern-updater.key` — private key (password-protected)
- `~/.tauri/tern-updater.key.pub` — public key (already in `tauri.conf.json`)
- its password: in your password manager only (the plain-text copy was deleted after
  backing it up)

Do this once:

1. Copy the key into the secret (`cat ~/.tauri/tern-updater.key`) and the password from
   your password manager into `TAURI_SIGNING_PRIVATE_KEY_PASSWORD`.
2. Keep the key file **and** the password backed up in your password manager.
   **If the private key or its password is lost, installed copies of Tern can never be
   updated again** (you would have to ship a new public key by hand).

Never commit either file. To rotate the key, generate a new pair, put the new public key
in `tauri.conf.json`, release that version signed with the **old** key, and only then switch
the secrets to the new key.

### Windows code signing (SSL.com eSigner)

CI signs with SSL.com's CodeSignTool (downloaded by the workflow from
`https://www.ssl.com/download/codesigntool-for-windows/`), called through
`scripts/sign-windows.ps1` for every file Tauri signs (the `.exe` inside the MSI and the MSI
itself). eSigner asks for a one-time code for each signature; in CI that code is computed
from the **TOTP secret**, so your phone isn't needed for releases.

To get the credential id and the TOTP secret (portal wording may change slightly):

1. Sign in at <https://secure.ssl.com/> and open **Orders**; open your code signing
   certificate order (**download** / **details**).
2. Under **SIGNING CREDENTIALS** you see the eSigner **credential ID** (a UUID): that is
   `ES_CREDENTIAL_ID`.
3. In the same section, choose to generate the **QR code** for eSigner (you may be asked for
   your eSigner PIN and the 2FA code from your phone). Next to/under the QR code SSL.com shows
   a **secret code** (base32 text): that is `ES_TOTP_SECRET`. Copy it.
4. **Scan the same QR code with your authenticator app on the phone as well.** Generating a
   new QR code replaces the previous secret, so the old entry on your phone stops working; the
   phone and CI must share this one secret.
5. Optional but recommended: in SSL.com's eSigner settings, check whether "malware blocker"
   pre-signing scans are on; if signing fails with a scan error, see SSL.com's CodeSignTool
   `scan_code` documentation.

Check that everything works before the first real release: tag a test version such as
`v0.1.1-rc.1` (the workflow doesn't care about the suffix; the version check below does, so
also set that version, see §2), watch the Windows job, then delete the draft and the tag.

Notes:
- `ES_PASSWORD` is passed to Java directly (not through `CodeSignTool.bat`), so special
  characters in it are fine.
- eSigner refuses a one-time code that was already used; the script waits for the next
  30-second window between two signatures (that's the short pause you'll see in the log).
- The CI runner's clock must be right (GitHub's runners are); "invalid OTP" otherwise
  usually means the secret belongs to another certificate or was regenerated.

## 2. Bump the version

The version lives in one place: `version` under `[workspace.package]` in the root
`Cargo.toml` (every crate and the app use it; `tauri.conf.json` has no version of its own, so
Tauri takes it from the app crate). Also keep `ui/package.json`'s `version` in step (cosmetic).

```sh
# e.g. 0.1.0 -> 0.2.0
sed -i 's/^version = "0.1.0"/version = "0.2.0"/' Cargo.toml
sed -i 's/"version": "0.1.0"/"version": "0.2.0"/' ui/package.json
cargo check -p tern           # updates Cargo.lock
```

Add a `<release version="0.2.0" date="YYYY-MM-DD">` entry at the top of `<releases>` in
`packaging/flatpak/dev.tern.app.metainfo.xml`. Run `scripts/ci.sh`, commit ("Release 0.2.0").

The workflow refuses to build when the tag (`v0.2.0`) and the `Cargo.toml` version differ.

## 3. Tag and build

Write the release notes (Markdown, user-facing) into a file and use it as the message of an
**annotated** tag: the workflow makes it the release description and the `notes` of
`latest.json`, which Tern shows under **What's new**.

```sh
$EDITOR /tmp/notes.md          # e.g. "- Tern can now be your default mail app\n- …"
git tag -a v0.2.0 -F /tmp/notes.md
git push origin main v0.2.0
```

Follow **Actions › Release**. It takes about 20–30 minutes (the Windows build is the slowest).
You can rebuild an existing tag from **Actions › Release › Run workflow** (input: the tag);
files of an existing *draft* are replaced.

## 4. Publish

1. **Releases** › the draft "Tern 0.2.0".
2. Check the files: `.AppImage`, `.deb`, `.rpm`, `.msi`, `-setup.exe`, `.flatpak`, the `.sig` files and
   `latest.json`.
3. Check the description (from the tag message). If you change it here, also change
   `"notes"` in `latest.json` (download it, edit, upload it again replacing the old one):
   Tern shows the notes from `latest.json`, not from the release page.
4. **Publish release.** From now on `…/releases/latest/download/latest.json` serves this
   version, and running copies of Tern find it within 6 hours (or at once with
   Settings › Help › Check now).

Don't mark a release as "pre-release" if users should get it: `latest` skips pre-releases.

## 5. Test an update

1. Install the **previous** release (e.g. the AppImage: `chmod +x Tern_*.AppImage`, run it; or
   the MSI on Windows).
2. Publish the new release (§4).
3. In the old copy: Settings › Help › **Check now**. It shows "Version X is available",
   downloads it (progress bar) and then offers **Restart to update**.
4. Restart: Tern installs the new version (AppImage: the file is replaced; .deb/.rpm: you're
   asked for the administrator password; Windows: a small installer window) and starts again.
   Settings › Help shows the new version.

A broken `latest.json` (for example a platform without signature) makes the check fail for
everyone, so look at it before publishing. Testing against a draft isn't possible (drafts
aren't public); use a throwaway repository or a pre-release you publish briefly if you need
a dry run.

## 6. Flatpak / Flathub

The workflow builds `Tern_<v>_x86_64.flatpak` from the .deb with
`packaging/flatpak/dev.tern.app.yml` (GNOME 51 runtime). Users can install it with
`flatpak install Tern_<v>_x86_64.flatpak`, but it doesn't update automatically that way.

For Flathub: fork `flathub/flathub`, submit `dev.tern.app.yml` + the metainfo, with the
`url`/`sha256` lines marked `release-deb` pointing at the published .deb of the release
(`sha256sum Tern_<v>_amd64.deb`). Before submitting: replace the placeholder screenshots in
the metainfo with real ones (`packaging/screenshots/`), add an `<update_contact>`, and run
`flatpak run --command=flatpak-builder-lint org.flatpak.Builder manifest dev.tern.app.yml`.
Each release then needs a PR to the Flathub repo updating those two lines.

## 7. Android (APK)

`release.yml` calls `.github/workflows/android.yml`, which builds a release-signed APK for 64-bit
ARM (`Tern_<version>_android-arm64.apk`) and adds it to the draft. The website's download page
links the newest published APK (from any release, see below).

- **Android alone** (a phone fix without rebuilding Linux/Windows): bump the version as in step 2
  (Cargo.toml + ui/package.json + lockfiles; the Flatpak metainfo only gets entries for desktop
  releases), then tag `android-v<version>` instead of `v<version>`:
  `git tag -a android-v0.1.23 -F notes.md && git push origin main android-v0.1.23`.
  The workflow builds only the APK into a draft named "Tern for Android <version>". Publish it
  **without** marking it latest: `gh release edit android-v0.1.23 --draft=false --latest=false`.
  `releases/latest` (desktop `latest.json`, the website's version) must stay on the newest
  desktop release; the next desktop release simply skips the Android-only version numbers.
  Tern on Android (from 0.1.23) finds updates in GitHub's release list (newest published release
  with an APK), so it sees both kinds; 0.1.22 and older only read `latest.json` and see the APK
  with the next desktop release. Obtainium follows every release with an APK.

- **Signing key:** `~/.tauri/tern-android-release.jks` (PKCS12, alias `tern`, RSA 4096, valid 30
  years) with its password in `~/.tauri/tern-android-release.pass`. GitHub secrets:
  `ANDROID_KEYSTORE` (the `.jks` as base64) and `ANDROID_KEYSTORE_PASSWORD`. **Keep a backup of
  both files** (password manager): every update must be signed with the same key, or Android
  refuses to install it over the old version and people have to uninstall first.
  SHA-256 of the certificate: `1B:40:3F:64:BC:56:33:B4:88:DA:D4:D1:A1:A2:70:77:48:87:E5:30:8D:05:F1:D5:92:2C:71:71:AB:5A:7D:40`.
- **Try the build without a release:** Actions › Android › Run workflow (a branch); the signed APK
  is kept as the workflow artifact `tern-android`.
- **Version:** `tauri.conf.json` has no version, so `android.yml` passes the one from `Cargo.toml`
  (`--config '{"version":"…"}'`); Tauri derives `versionCode` from it (0.1.3 → 1003), so every
  release counts as newer. Without it the APK would be 1.0 / versionCode 1 every time. Local
  APKs: pass the same `--config`.
- **Updates:** Tern's updater doesn't run on Android (an app may not install itself). People
  install the new APK over the old one, or use Obtainium (follows GitHub releases).
- **Test builds:** `~/Android/tern-test.jks` is only for local test APKs; an APK signed with it
  can't be updated by a release APK (uninstall first).
- F-Droid and Google Play sign with their own keys: an APK from GitHub and one from a store can't
  update each other.

## Building locally

```sh
cargo tauri build --bundles deb,rpm,appimage      # Linux, unsigned updater artifacts off
```

Local builds don't produce updater artifacts or sign anything (that is only switched on by
`src-tauri/tauri.release.conf.json`, which the workflow passes with `--config`). To produce
signed updater files locally:

```sh
export TAURI_SIGNING_PRIVATE_KEY="$(cat ~/.tauri/tern-updater.key)"
read -rs TAURI_SIGNING_PRIVATE_KEY_PASSWORD && export TAURI_SIGNING_PRIVATE_KEY_PASSWORD   # paste from the password manager
cargo tauri build --bundles appimage --config '{"bundle":{"createUpdaterArtifacts":true}}'
```
