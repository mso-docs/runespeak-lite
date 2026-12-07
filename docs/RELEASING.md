# Alpha release procedure

Commits alone stay local. After connecting this repository to GitHub, pushes and pull requests run checks and build artifacts; no release is published automatically.

## First setup

The GitHub remote is `https://github.com/mso-docs/runespeak-lite.git`. Push changes to that repository. Workflows use the built-in GitHub token; no publishing token or PyPI account is needed. The current application version is 0.2.0a1 (desktop `pyproject.toml` and Android `android/app/build.gradle.kts` `versionName`; raise Android's `versionCode` with every APK you ship).

## Every pushed commit

The Alpha checks and builds workflow runs Linux tests under Xvfb, exercises document/OCR conversion and browser handlers, builds Python packages and a clean source bundle, checks contents/checksums, and uploads the assets as a workflow artifact for 14 days. It does not download speech models or require sound hardware. Real inference remains an opt-in local smoke test.

The **macOS and Windows checks and bundles** workflow (`.github/workflows/desktop-bundles.yml`) runs on every push and pull request:

- **lock-sync** checks that `uv.lock` is current and that `packaging/requirements-bundle.txt` matches it.
- **tests** runs the unit tests on `macos-15-intel`, `macos-15` (Apple Silicon) and `windows-latest`. The desktop layout tests also run there but are informational only.
- **bundle** builds self-contained bundles with `packaging/build_bundle.py --smoke` and uploads them as workflow artifacts for 14 days: `Runespeak-Lite-<version>-macos-x86_64.dmg`, `…-macos-aarch64.dmg`, `…-windows-x64-setup.exe` (Inno Setup, installed with Chocolatey) and `…-windows-x64-portable.zip`, each with `SHA256SUMS-*` and `BUILD-MANIFEST-*.json`.

It never creates tags or releases. The macOS bundles are ad-hoc signed and not notarized; the Windows installer is unsigned.

## Prepare an unpublished release

1. Set the next alpha version in pyproject.toml, run uv lock, update release notes, and commit/push.
2. Create and push the matching tag, for example:
   ~~~bash
   git tag v0.2.0a1
   git push origin v0.2.0a1
   ~~~
3. In GitHub Actions choose Prepare draft alpha release, then Run workflow. Select that same tag in the ref selector and enter v0.2.0a1 as the tag input. The workflow refuses a version/tag/commit mismatch.
4. CI reruns and attaches validated assets to an unpublished draft prerelease. Review it under Releases. Publication is a separate manual action in GitHub's release editor.

Pushing a tag alone runs checks/builds and does not create or publish a release. The draft action intentionally fails if that release already exists, rather than silently modifying it.

## Build locally

~~~bash
uv sync --frozen
uv build
python3 scripts/build-deb.py
python3 scripts/package-release.py
python3 scripts/verify-release.py
~~~

Use a clean dist directory for each version. Review docs/alpha-release-notes.md before preparing a draft. The application is licensed under Apache-2.0; include LICENSE and NOTICE in distributions. Model/runtime/voice licenses remain separate from the application.

The `.deb` targets x86-64 Ubuntu 24.04+ / Debian 12+. It installs the launcher, icons and packaged wheel, then uses a per-user, per-version Python environment with hash-checked dependencies exported from uv.lock. First launch requires internet and shows setup progress. Model downloads remain separate. Building requires `dpkg-deb` and `uv`; no root or system installation is needed to build. macOS and Windows bundles are built separately; see below.

## Build macOS and Windows bundles locally

Run on the target system (macOS bundles on a Mac, Windows bundles on Windows), with any Python 3.11 or newer:

~~~bash
python3 packaging/build_bundle.py --output release --smoke       # add --tts-smoke to synthesize one sentence
~~~

The script downloads a relocatable CPython 3.14 from python-build-standalone (with Tk), installs `packaging/requirements-bundle.txt` as hash-checked binary wheels, and copies the `runespeak` package into it. On macOS it writes `release/Runespeak Lite.app` and a `.dmg`; on Windows it writes the portable `.zip` and, when Inno Setup's `iscc` is installed, the setup `.exe`. Universal macOS builds are not produced because `ptts`, NumPy and PDFium ship separate Intel and Apple Silicon wheels; build each architecture on its own runner.

After changing dependencies, run `uv lock`, then regenerate and check the bundle requirements:

~~~bash
python3 scripts/check-bundle-requirements.py --write
python3 scripts/check-bundle-requirements.py
~~~


## Build the Android APK

The Android app lives in `android/` (Kotlin, no AndroidX; minSdk 26, targetSdk 35). It needs JDK 17, the Android SDK (platform 35, build-tools 35), NDK 27.2.12479018 and CMake 3.22.1. The NDK build downloads LAME 3.100 and checks its SHA-256 before compiling it.

~~~bash
cd android
./gradlew testReleaseUnitTest          # JVM tests, including desktop parity fixtures
./gradlew assembleRelease              # unsigned unless RUNESPEAK_SIGNING is set
~~~

To sign, keep the keystore and its passwords outside the repository and point `RUNESPEAK_SIGNING` at a properties file with `storeFile`, `storePassword`, `keyAlias` and `keyPassword` (owner-only permissions, for example `chmod 600`):

~~~bash
RUNESPEAK_SIGNING=/path/outside/repo/signing.properties ./gradlew assembleRelease
apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
~~~

Every update must be signed with the same key; Android refuses to install an update signed with a different one, so back the keystore up somewhere safe. Rename the APK to `Runespeak-Lite-<version>-android.apk` and attach it, with its SHA-256, to the draft release by hand. The release workflow does not build Android yet.

The desktop/Android parity fixture (`android/app/src/test/resources/parity.json`) holds passages and document keys produced by the Python code. `tests/test_parity.py` fails when the Python output drifts from the fixture; then update the fixture from the Python functions so both apps keep agreeing on positions and bookmarks.
