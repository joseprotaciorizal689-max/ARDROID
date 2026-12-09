# Third-Party Notices and Attribution

ARDROID's original Kotlin, Jetpack Compose, C++20 NDK, and build configuration source files are licensed under the **MIT License** (see [`LICENSE`](LICENSE)).

Bundled fonts, third-party libraries compiled into the application, test dependencies, and optional external toolchains/cores remain under their respective licenses below.

---

## 1. Bundled Typography (`app/src/main/res/font/`)

| Font File | Family | License |
| --- | --- | --- |
| `inter.ttf` | Inter | SIL Open Font License 1.1 (`OFL-1.1`) |
| `jetbrains_mono.ttf` | JetBrains Mono | SIL Open Font License 1.1 (`OFL-1.1`) |
| `space_grotesk.ttf` | Space Grotesk | SIL Open Font License 1.1 (`OFL-1.1`) |

---

## 2. Runtime Libraries (`gradle/libs.versions.toml` & `app/build.gradle.kts`)

| Component | Group / Artifact | License |
| --- | --- | --- |
| Kotlin & Coroutines / Serialization | `org.jetbrains.kotlin:*`, `org.jetbrains.kotlinx:*` | Apache License 2.0 |
| AndroidX Core, Activity, Lifecycle, Navigation, DataStore, Room | `androidx.*` | Apache License 2.0 |
| Jetpack Compose UI, Material 3, Material Icons | `androidx.compose.*` | Apache License 2.0 |
| OkHttp & Logging Interceptor | `com.squareup.okhttp3:okhttp`, `logging-interceptor` | Apache License 2.0 |
| Moshi | `com.squareup.moshi:moshi-kotlin`, `moshi-kotlin-codegen` | Apache License 2.0 |
| Apache Commons Compress | `org.apache.commons:commons-compress` | Apache License 2.0 |
| XZ for Java | `org.tukaani:xz` | 0BSD / Public Domain |
| Google Devtools KSP, Google Services & Secrets Gradle Plugin | `com.google.devtools.ksp`, `com.google.gms.google-services`, `secrets-gradle-plugin` | Apache License 2.0 |

---

## 3. Test Dependencies (Not Shipped in Release/Debug APKs)

| Component | License |
| --- | --- |
| JUnit 4 (`junit:junit`) | Eclipse Public License 1.0 (`EPL-1.0`) |
| AndroidX Test & Compose Test (`androidx.test.*`, `androidx.compose.ui:ui-test-*`) | Apache License 2.0 |
| Kotlinx Coroutines Test (`org.jetbrains.kotlinx:kotlinx-coroutines-test`) | Apache License 2.0 |
| Robolectric (`org.robolectric:robolectric`) | MIT License |

---

## 4. User-Downloaded External Cores, Libraries, and Cross-Compilers

Board support packages, SDKs, Arduino libraries, and external GCC/binutils toolchains fetched by the user at runtime (or built separately via `.github/workflows/build-esp32-bionic-toolchain.yml`) are **not** authored or relicensed by ARDROID:

- **GNU GCC, Binutils, crosstool-NG, AVR-GCC, ARM-None-EABI**: GPL v2 / GPL v3 (with GCC Runtime Library Exception where applicable).
- **Newlib / AVR-LibC**: Modified BSD / BSD-3-Clause.
- **Espressif ESP-IDF & `arduino-esp32`**: Apache License 2.0 / LGPL v2.1 (per upstream component).
- **Arduino AVR Core & Official Arduino Libraries**: LGPL v2.1+ / MIT / BSD (per upstream `library.properties` / `LICENSE`).
- **Raspberry Pi Pico Core (`arduino-pico`) & Pico SDK**: LGPL v2.1 / BSD-3-Clause.
