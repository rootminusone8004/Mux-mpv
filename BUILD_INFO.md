# Build Information

## Project Information
  - **Project Name:** Mux-mpv
  - **Package Name:** com.mhrahmankwoshik.muxmpv

## Build Environment
  - **Android Studio / IntelliJ IDEA (Community Edition):** Ladybug or later
  - **Gradle Version:** 8.12
  - **Language:** Java
  - **Java Version:** 17 (Source & Target compatibility), JDK 17 or 21 (Build)

## SDK and Tools
  - **compileSdkVersion:** 35
  - **minSdkVersion:** 24
  - **targetSdkVersion:** 35

## Gradle
  - **AGP Version:** 8.7.3

## Dependencies
  - `androidx.appcompat:appcompat:1.7.0`
  - `com.google.android.material:material:1.12.0`
  - `androidx.constraintlayout:constraintlayout:2.2.0`
  - `androidx.media3:media3-exoplayer:1.5.1`
  - `androidx.media3:media3-ui:1.5.1`

## Build Status
  - **Success:** Yes

---

## Build Instructions

### Terminal

1. **Install prerequisites**
   - Java Development Kit (JDK 17 or 21)
   - Android SDK (API 35)

2. **Run unit tests**
   ```bash
   ./gradlew testDebugUnitTest
   ```

3. **Build Debug APK**
   ```bash
   ./gradlew assembleDebug
   ```
   Output: `app/build/outputs/apk/debug/app-debug.apk`.

4. **Build Release APK**
   ```bash
   ./gradlew assembleRelease
   ```
   Output: `app/build/outputs/apk/release/app-release.apk`. Signed with `app/release.jks` when it exists
   (passwords from `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`), otherwise with the debug key.

5. **Install via ADB**
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

### Fastlane

```bash
bundle install
bundle exec fastlane test      # unit tests
bundle exec fastlane build     # debug APK
bundle exec fastlane release   # release APK
bundle exec fastlane beta      # clean + release APK
```

---

## Releasing

1. Add a `## [X.Y.Z] - date` section at the top of `CHANGELOG.md`.
2. Commit with the message `vX.Y.Z`. The `post-commit` hook sets the README release badge to
   that version and folds it into the same commit. Enable the hook once per clone:
   `git config core.hooksPath .githooks`
3. Push to `main` (or push a `vX.Y.Z` tag). GitHub Actions runs the unit tests, builds the
   signed release APK with `versionName` X.Y.Z and `versionCode` X·10000 + Y·100 + Z, and
   publishes a GitHub Release with `Mux-mpv-vX.Y.Z.apk`, `Mux-mpv-latest.apk` and the changelog
   section as notes.

### Signing secrets (repository → Settings → Secrets → Actions)

| Secret | Value |
| :--- | :--- |
| `RELEASE_KEYSTORE_BASE64` | `base64 -w0 app/release.jks` |
| `RELEASE_KEYSTORE_PASSWORD` | keystore password |
| `RELEASE_KEY_ALIAS` | key alias |
| `RELEASE_KEY_PASSWORD` | key password |

Without them the workflow signs with a debug key, which works but can't update an install
signed with your release key.
