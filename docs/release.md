# Release checklist

Sideload releases of Porthole are signed APKs attached to a GitHub prerelease.
Secrets, APKs and seeds stay out of Git.

## 1. One-time keystore setup

Create the release keystore outside the repository and back it up with its passwords
offline. Losing it means no future APK can upgrade an installed build.

```sh
mkdir -p ~/.config/porthole
keytool -genkeypair -v \
  -keystore ~/.config/porthole/porthole-release.jks \
  -alias porthole \
  -keyalg RSA -keysize 4096 -validity 10000
```

Record its certificate SHA-256 once; it identifies the signer in every release:

```sh
keytool -list -v -keystore ~/.config/porthole/porthole-release.jks -alias porthole |
  grep 'SHA256:'
```

## 2. Configure signing (outside Git)

Either create `keystore.properties` in the repository root (gitignored, never commit it):

```properties
storeFile=/home/<user>/.config/porthole/porthole-release.jks
storePassword=...
keyAlias=porthole
keyPassword=...
```

or set environment variables `PORTHOLE_KEYSTORE_FILE`, `PORTHOLE_KEYSTORE_PASSWORD`,
`PORTHOLE_KEY_ALIAS`, `PORTHOLE_KEY_PASSWORD`. Debug builds need neither. Packaging a
release APK or bundle (`assembleRelease`, `bundleRelease`) fails clearly when signing is
not configured; other tasks such as `lintRelease` still run.

## 3. Version

In `app/build.gradle.kts`, set `versionName` and `versionCode`. `0.1.0` is
`versionCode = 1`; every published APK must increase `versionCode` by at least one,
even for a same-name rebuild, so it can replace an installed build. Commit the bump.

Name tags exactly `v<major>.<minor>.<patch>`: the app's update check ignores any other form.

## 4. Verify and build

From the repository root, run the gate and build the signed APK:

```sh
./gradlew --offline --continue detekt ktlintCheck lint test :native:buildPortholeAppine
./gradlew --offline :konsist:test
./gradlew --offline :app:assembleRelease
```

The APK is `app/build/outputs/apk/release/app-release.apk`.

An unsigned build is only for dry-running inspections before keys exist:

```sh
./gradlew --offline -Pporthole.unsignedRelease=true :app:assembleRelease
```

That writes `app/build/outputs/apk/release/app-release-unsigned.apk` and is not shippable.

## 5. Inspect the exact APK

Run the inspection script on the APK that will be published (add `--unsigned` only for a
dry run):

```sh
scripts/inspect-release.sh app/build/outputs/apk/release/app-release.apk
```

It checks, with `aapt2`, `unzip`, `zipalign` and `apksigner` from the newest SDK build-tools:

- manifest package `com.tamimarafat.porthole`, `versionCode`, `versionName`, SDK levels;
- native libraries are `arm64-v8a` only and include `libappine.so`;
- `assets/rootfs.tgz` matches the Debian version and SHA-256 pinned in
  `scripts/fetch-seed`;
- `assets/notices/` contains the upstream notices, the Debian package and source list, AGPL-3.0 text and Porthole's license;
- `zipalign -c -P 16 4` passes (4-byte alignment and 16 KB page-aligned uncompressed `.so`);
- `apksigner verify --print-certs` passes and prints the signer certificate SHA-256;
- prints the APK SHA-256.

Record all of it in the release notes. The signer certificate SHA-256 must match step 1.

Then collect the Debian sources of that APK. The GPL requires them beside the APK for as long as
it is published; a link to Debian's archive is not enough.

```sh
scripts/fetch-sources app/build/outputs/apk/release/app-release.apk /path/outside/the/repo
```

## 6. Device run

With explicit authorization and the APK above:

```sh
sha256sum app/build/outputs/apk/release/app-release.apk
adb install -r app/build/outputs/apk/release/app-release.apk
```

Record the device model, Android version, the APK SHA-256 and the results for: launch,
creating a workspace, running a command, network on/off, upgrade over the previous
release (same signer), and uninstall/reinstall. No release ships with untested or
mismatched digests.

## 7. GitHub prerelease

The APK must be built from the tested commit on `main`. Tag that commit on `main` and
publish from the tag; never publish from a short-lived branch:

```sh
git switch main
git log --oneline -1   # must be the tested, built commit
git tag -a v0.1.0 -m "Porthole v0.1.0"
git push origin main v0.1.0
gh release create v0.1.0 \
  --prerelease \
  --title "Porthole v0.1.0 (pre-alpha)" \
  --notes-file /path/to/release-notes.md \
  app/build/outputs/apk/release/app-release.apk \
  /path/outside/the/repo/debian-<version>-sources.tar
```

The notes must include: version name and `versionCode`, commit and tag, APK SHA-256,
signer certificate SHA-256, Debian seed version and SHA-256, inspection result, device
model/Android version/results against the same APK SHA-256, a note that it is unsigned
by a Play/store key and installed by sideload, where the AGPL-3.0 source for the tag is,
and the known pre-alpha limitations. Never commit an APK or keystore.

## Release notes template

```markdown
Porthole v0.1.0 (versionCode 1), pre-alpha, sideload APK.

- Commit/tag:
- APK: app-release.apk
- APK SHA-256:
- Signer certificate SHA-256:
- Debian seed: <version> sha256 <digest>
- Checks: scripts/inspect-release.sh passed (manifest, ARM64-only libs, notices, alignment, signature)
- Device: <model>, Android <version>, APK SHA-256 <digest>: <results>
- Source (AGPL-3.0): https://github.com/Ferngeist/porthole/tree/v0.1.0
- Debian package sources: debian-<version>-sources.tar, attached
- Upgrading keeps workspaces, guest files (including saved notes), job history and saved keep-running commands. Note editing is removed, so unsaved note drafts are discarded.
```
