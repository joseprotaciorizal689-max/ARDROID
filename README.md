# ARDROID — Native Android IDE for Arduino, ESP32 & Raspberry Pi Pico

**ARDROID** is a native Kotlin + Jetpack Compose + Android NDK (C++20) embedded development IDE designed for Android phones and tablets, targeting **Arduino AVR**, **Espressif ESP32**, and **Raspberry Pi Pico / Pico 2** firmware development.

---

## Features

- **Native C++20 NDK Engine (`libardroid_native.so`)**:
  - Real Arduino `.ino` sketch preprocessor (`ino_preprocessor.cpp`): comment/string-safe prototype extraction, `#include <Arduino.h>` injection, and `#line` directive mapping.
  - Intel HEX (`.hex`) parser, checksum validator, and generator (`firmware_tools.cpp`).
  - Microsoft UF2 512-byte block builder & verifier (`firmware_tools.cpp`) supporting `RP2040` (`0xe48bff56`), `RP2350-ARM-S` (`0xe48bff59`), `ESP32-S2`, and `ESP32-S3` family IDs.
  - ESP32 `0xE9` firmware image header inspector.
  - ELF64 / `PT_INTERP` Bionic compatibility inspector (`elf_inspector.cpp`) and POSIX `fork`/`execve` process capability probe (`process_runner.cpp`).
  - Fast C/C++ syntax tokenizer, code folding scanner, and brace diagnostics (`code_lexer.cpp`).
- **Multi-Tab C/C++ Code Editor**:
  - Syntax highlighting, line numbers, bracket matching, code folding ranges, auto-indent, undo/redo stacks, search & replace, auto-save, autocomplete chips, and clickable compiler diagnostics.
  - Supports `.ino`, `.c`, `.cpp`, `.h`, `.hpp`, `.cxx`, `.S`, `.s`, `.json`, `.txt`, `.cmake`.
- **Project Management**:
  - Create, open, rename, duplicate, delete, import (`.zip`), and export (`.zip`) projects with platform-specific templates (Arduino Sketch, ESP-IDF CMake, Pico SDK CMake).
- **Board Manager**:
  - Syncs live official `package_index.json`, `package_esp32_index.json`, and `package_rp2040_index.json` manifests, caches them offline, verifies SHA-256 checksums, extracts `.tar.bz2`/`.tar.xz`/`.tar.gz`/`.zip` archives, and parses real `boards.txt` and `platform.txt` files.
- **Library Manager**:
  - Streams official `library_index.json.gz` for offline search, searches live GitHub repositories, checks `library.properties` dependencies and board architecture compatibility, and installs ZIP archives locally.
- **Local Compilation Engine**:
  - Preprocesses sketches, resolves local libraries and `boards.txt`/`platform.txt` flags, locates executable cross-compilers, runs real compiler/linker/objcopy processes, parses GCC diagnostics, and inspects generated `.hex`/`.bin`/`.uf2` artifacts.
  - Strictly honest: never simulates compilation or fabricates firmware output when an executable compiler binary is missing or blocked by Android SELinux W^X.
- **USB OTG Firmware Uploader & Serial Monitor**:
  - Pure Android `UsbManager` host drivers for **CDC-ACM**, **CP210x**, **CH340/CH9102**, **FTDI**, **PL2303**, and **RP2040/RP2350 BOOTSEL**.
  - Implements **AVR STK500v1** (`arduino`), **STK500v2** (`wiring`), **AVR109** (`avr109`), **ESP32 SLIP ROM Bootloader** (`esptool`), and **Raspberry Pi Pico UF2** SAF volume writer.
  - Live Serial Monitor with baud rate selection (`9600`–`921600`), pause/resume, auto-scroll, timestamps, and TX newline toggle.
- **Offline-First & Adaptive UI**:
  - Tablet `NavigationRail` + multi-pane Explorer/Editor/Console layout; compact phone `NavigationBar` + modal Explorer/Console sheets; Dark & Light themes.

---

## Supported Platforms & Boards

- **Arduino AVR (`arduino:avr`)**: Arduino Uno R3, Arduino Nano (ATmega328P), Arduino Mega 2560, Arduino Leonardo, Arduino Micro, and additional boards parsed from installed `boards.txt`.
- **Espressif ESP32 (`esp32:esp32`)**: ESP32 Dev Module (WROOM-32), ESP32 WROVER, ESP32-S2, ESP32-S3 Dev Module, ESP32-S3 CAM, ESP32-C3 (RISC-V), ESP32-C6 (RISC-V).
- **Raspberry Pi Pico (`rp2040:rp2040`)**: Raspberry Pi Pico, Pico W, Pico 2 (RP2350), Pico 2 W (RP2350).
- *(STM32 is intentionally excluded in this initial version.)*

---

## Architecture

- `core/model`, `core/nativebridge`: Domain models and JNI bridge (`NativeBridge.kt`)
- `cpp/`: C++20 NDK library (`CMakeLists.txt`, `ardroid_native.cpp`, `ino_preprocessor.cpp`, `firmware_tools.cpp`, `elf_inspector.cpp`, `code_lexer.cpp`, `process_runner.cpp`)
- `storage/`: Room database (`ArdroidDatabase.kt`), DataStore (`SettingsRepository.kt`), disk workspace & ZIP manager (`WorkspaceStorageManager.kt`)
- `project/`: Multi-platform project lifecycle & templates (`ProjectManager.kt`)
- `editor/`: Syntax highlighting, auto-indent, bracket matching, search/replace (`CodeEditorEngine.kt`)
- `boardmanager/`: `package_index.json` & `boards.txt`/`platform.txt` parsers & repository
- `librarymanager/`: Streaming `library_index.json.gz` & GitHub repository installer
- `toolchain/`: ELF64/Bionic/W^X probe & toolchain archive manager
- `compiler/`: Real local build pipeline (`CompilerEngine.kt`)
- `usb/`, `uploader/`, `serialmonitor/`: Android USB Host drivers, hardware bootloader protocols, and serial console
- `ui/`: Jetpack Compose adaptive shell & 7 feature screens

---

## Installation & Build Instructions

### Prerequisites
- JDK 21 (Temurin)
- Gradle 9.3.1 (matches `gradle/wrapper/gradle-wrapper.properties`)
- Android SDK Platform 36, Build Tools 36.0.0, **NDK `27.3.13750724`**, **CMake `3.22.1+`**

### Local Build
```bash
gradle assembleDebug
gradle :app:testDebugUnitTest
```

### GitHub Actions Debug APK Download
Every push or manual `workflow_dispatch` triggers `.github/workflows/build-apk.yml`:
1. Open the repository **Actions** tab on GitHub.
2. Select the latest **Build ARDROID Debug APK** run and download the **`ARDROID-debug-apk`** artifact (`app-debug.apk`), or check **Releases** for prerelease debug builds.

---

## Toolchain Architecture & Android API 36 W^X Investigation

### Root Cause of `filesDir` Execution Failures
1. **SELinux W^X (`targetSdk >= 29`, including API 36)**: Android's `untrusted_app` SELinux domain denies `execve()` (`EACCES`, errno 13) for files labeled `app_data_file` (`context.filesDir`, `context.cacheDir`), even when `chmod 0755` succeeds.
2. **ABI & Dynamic Linker Mismatch in Upstream Archives**: Official `package_index.json` tool downloads target desktop Linux (`aarch64-linux-gnu` glibc, `PT_INTERP=/lib/ld-linux-aarch64.so.1`) rather than Android Bionic (`/system/bin/linker64`).
3. **Google Play Integrity Policy**: Play Store apps must not download and execute external `.so` or native binaries at runtime; native binaries must reside in the signed APK/AAB (or Play Feature Delivery modules).

### ARDROID's Android-Compatible Native Compiler Architecture
How established Android IDEs (e.g., ArduinoDroid) execute real offline native compilers without root or disabling Android security:
- **NDK Bionic PIE Executables Packaged as `jniLibs/<abi>/lib<tool>.so`**:
  - Compiled with Android NDK (`-fPIE -pie -static-libstdc++ -Wl,-z,max-page-size=16384`) producing `ET_DYN` Position-Independent Executables with `PT_INTERP=/system/bin/linker64` and 16 KB (`0x4000`) segment alignment.
  - Packaged with `useLegacyPackaging = true` (`android:extractNativeLibs="true"`), so Android PackageManager extracts them into `context.applicationInfo.nativeLibraryDir` (read-only `apk_data_file`, executable by `untrusted_app`).
- **ARDROID Built-In Compiler PoC (`libardroid_avrcc.so`)**:
  - Cross-compiled automatically during Gradle builds (`compileNativePieExecutables`) for `arm64-v8a`, `armeabi-v7a`, and `x86_64`.
  - Runs as a genuine child OS process via `ProcessBuilder` / `execve()` from `nativeLibraryDir`, compiling freestanding Arduino/C code into real **ATmega328P / ATmega2560 / ATmega32U4 Intel HEX (`.hex`)** and **RP2040 / RP2350 Thumb-1 UF2 (`.uf2`)**, plus GCC-format diagnostics.
- **In-Process JNI Engine (`libardroid_native.so`)**:
  - C++20 sketch preprocessor, Intel HEX / UF2 codecs, syntax lexer, and ELF64/execve probe run in-process without spawning `execve()`.
- **API 36 Live PoC Suite (`Toolchains` tab -> `Run PoC`)**:
  - Runs 4 live device tests: `nativeLibraryDir` PIE execution, child-process Blink `.hex`/`.uf2` compilation, an empirical `filesDir` W^X control experiment using an identical copied Bionic PIE binary, and in-process JNI verification.
- **What Remains Blocked / External**:
  - Full desktop `avr-g++` / Espressif Xtensa+RISC-V ESP-IDF / ARM-GCC C++20 STL & CMake SDKs cannot be executed from `filesDir` on API 29+ unless packaged inside APK/AAB or Play Feature Delivery `jniLibs` modules compiled for Android Bionic with 16 KB ELF alignment. ARDROID never fakes missing ESP32/CMake builds.

---

## USB Upload Instructions

1. Connect your microcontroller via a USB OTG cable/adapter.
2. Open **Serial** or **Editor** and tap the USB device chip to grant Android USB Host permission.
3. For **Arduino Uno / Nano / Mega / Leonardo**, select the compiled `.hex` build and tap **Upload** (STK500v1 / STK500v2 / AVR109).
4. For **ESP32 / S2 / S3 / C3 / C6**, tap **Upload** (uses `esptool` SLIP ROM bootloader; hold `BOOT` if your board lacks auto-reset).
5. For **Raspberry Pi Pico / Pico 2**, hold `BOOTSEL` while connecting (or use 1200bps CDC touch), tap **Upload**, and select the mounted `RPI-RP2` / `RP2350` volume in Android's folder picker.

---

## Implementation & Verification Status

- **Implemented & Build-Verified in Container**:
  - `gradle assembleDebug` builds both `libardroid_native.so` and `libardroid_avrcc.so` for `arm64-v8a`, `armeabi-v7a`, and `x86_64` into `app/build/outputs/apk/debug/app-debug.apk`.
  - Verified via NDK `llvm-readelf` that both `libardroid_avrcc.so` (`ET_DYN` PIE, `PT_INTERP=/system/bin/linker64`, `NEEDED: libm.so, libdl.so, libc.so`) and `libardroid_native.so` have `0x4000` (16 KB) `LOAD` segment alignment, and merged manifest declares `android:extractNativeLibs="true"`.
  - Pure JVM unit tests (`gradle :app:testDebugUnitTest --tests "com.example.ArdroidPureUnitTest" --tests "com.example.ExampleUnitTest"`) pass.
- **Requires Live Android API 36 Device / Emulator Verification**:
  - Live `execve()` from `nativeLibraryDir`, `filesDir` `EACCES` control comparison via the in-app **API 36 Native Exec PoC**, and physical USB OTG hardware flashing cannot run directly inside the cloud build container because no Android emulator or ADB device is attached here.
  - Note: Offline Robolectric artifact fetching (`MavenArtifactFetcher`) requires Maven Central access disabled in the container sandbox.
