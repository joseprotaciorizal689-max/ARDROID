# Contributing to ARDROID

Thank you for contributing to **ARDROID**! This guide covers repository setup, coding conventions, testing, and licensing requirements.

## 1. Development Environment

- **JDK**: Temurin JDK 21
- **Gradle**: `9.3.1` (pinned in `gradle/wrapper/gradle-wrapper.properties`)
- **Android SDK / NDK**:
  - `compileSdk = 36` (`targetSdk = 36`, `minSdk = 24`)
  - Android Build Tools `36.0.0`
  - **NDK `27.3.13750724`**
  - **CMake `3.22.1`**

## 2. Building and Testing Locally

```bash
# Build debug APK (includes C++20 JNI engine & bundled ardroid_avrcc Bionic PIE executable)
gradle assembleDebug

# Run pure JVM unit tests (fast, works offline)
gradle :app:testDebugUnitTest --tests "com.example.ArdroidPureUnitTest" --tests "com.example.ExampleUnitTest"

# Run full unit test suite including Robolectric (requires Maven Central access first run)
gradle :app:testDebugUnitTest
```

## 3. Contribution Standards

- **Truthful Diagnostics**: Never fake compilation output, mask incompatible glibc/non-PIE binaries, or weaken Android SELinux/W^X guarantees.
- **APK Upgrade Compatibility**: Never change `applicationId` (`com.aistudio.ardroid.izvgxd`) or remove/alter the debug signing setup (`debug.keystore.base64`). Keep `versionCode` monotonically increasing for CI builds.
- **Room / Storage Safety**: Any schema updates to `ArdroidDatabase` must include a proper Room migration or backward-compatible schema handling.
- **Licensing**: By submitting a pull request, you agree that your original contributions are licensed under the repository's **MIT License** (`LICENSE`). Any newly added third-party dependencies, assets, or fonts must be documented in `THIRD_PARTY_NOTICES.md`.

## 4. Reporting Bugs & Hardware Feedback

Hardware reports (ESP32, ESP32-S3, C3/C6, CH340/CH9102, CP210x, FTDI, Pico BOOTSEL) are especially valuable. Include:
1. Device model & Android version / API level
2. USB bridge chip VID:PID shown in ARDROID's Serial Monitor
3. Target board & board core version (e.g., `esp32:esp32` v3.x vs v2.x)
4. Exact build or Serial Monitor log output
