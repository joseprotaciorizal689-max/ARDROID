# ARDROID — Native Android IDE for Arduino, ESP32 & Raspberry Pi Pico

**ARDROID** is a native Kotlin + Jetpack Compose + Android NDK (C++20) embedded development IDE designed for Android phones and tablets, targeting **Arduino AVR**, **Espressif ESP32**, and **Raspberry Pi Pico / Pico 2** firmware development.

---

## 🌟 First External Tester — Special Thanks

A heartfelt thank-you to **[@thomastemitopemichael](https://github.com/thomastemitopemichael)**, ARDROID's **first external tester**.

- **Early Real-World Testing**: He was among the first people outside the original development process to test ARDROID on real hardware.
- **Constructive Issue Reports & Forking**: His candid bug reports, feedback, and exploration building upon ARDROID through his own fork surfaced critical areas needing attention.
- **Key Feedback Areas**: His testing specifically highlighted **ESP32 compilation and toolchain compatibility**, **Serial Monitor stability**, **USB OTG connectivity**, and **ESP32 board core version selection**.
- **Ongoing Work**: ARDROID remains under active development, and ongoing work continues across these areas based on real-world testing and community feedback.

Thank you for helping shape ARDROID when it mattered most. You're part of ARDROID's early history! 🚀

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
  - Syncs live official `package_index.json`, `package_esp32_index.json`, and `package_rp2040_index.json` manifests, caches them offline, lets users **choose and switch between compatible core versions** (e.g., `esp32:esp32` 2.x vs 3.x), verifies SHA-256 checksums, extracts `.tar.bz2`/`.tar.xz`/`.tar.gz`/`.zip` archives, and parses real `boards.txt` and `platform.txt` files.
- **Library Manager**:
  - Streams official `library_index.json.gz` for offline search, searches live GitHub repositories, checks `library.properties` dependencies and board architecture compatibility, and installs ZIP archives locally.
- **Local Compilation Engine**:
  - Preprocesses sketches, resolves local libraries and `boards.txt`/`platform.txt` flags, locates executable cross-compilers, runs real compiler/linker/objcopy processes (including direct Bionic `cc1`/`cc1plus -> as -> ld` stage orchestration for `jniLibs`-packaged Xtensa and RISC-V ESP32 toolchains), generates ELF-to-BIN `0xE9` firmware images with valid `app_elf_sha256` and partition tables, parses GCC diagnostics, and inspects generated `.hex`/`.bin`/`.uf2` artifacts.
  - Strictly honest: never simulates compilation or fabricates firmware output when an executable compiler binary or target sysroot is missing or blocked by Android SELinux W^X.
- **USB OTG Firmware Uploader & Serial Monitor**:
  - Pure Android `UsbManager` host drivers for **CDC-ACM** (including QinHeng CH9102/CH343 `0x1A86:0x55D4` USB Single Serial), **CP210x**, **CH340/CH341**, **FTDI**, **PL2303**, and **RP2040/RP2350 BOOTSEL**.
  - Implements **AVR STK500v1** (`arduino`), **STK500v2** (`wiring`), **AVR109** (`avr109`), **ESP32 SLIP ROM Bootloader** (`esptool`), and **Raspberry Pi Pico UF2** SAF volume writer.
  - Live Serial Monitor with generational connection locking (idle read timeouts keep connections alive cleanly), OS permission grant auto-connect, USB detach recovery, Activity config-change survival, baud rate selection (`9600`–`921600`), pause/resume, auto-scroll, timestamps, and TX newline toggle.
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
- `boardmanager/`: `package_index.json` & `boards.txt`/`platform.txt` parsers & versioned core repository
- `librarymanager/`: Streaming `library_index.json.gz` & GitHub repository installer
- `toolchain/`: ELF64/Bionic/W^X probe, target C++/Newlib sysroot inspection & toolchain archive manager
- `compiler/`: Real local build pipeline (`CompilerEngine.kt`, `Esp32PartitionBuilder.kt`)
- `usb/`, `uploader/`, `serialmonitor/`: Android USB Host drivers, hardware bootloader protocols, and resilient serial console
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
gradle :app:testDebugUnitTest --tests "com.example.ArdroidPureUnitTest" --tests "com.example.ExampleUnitTest"
```

### GitHub Actions Debug APK Download & In-Place Upgrades
Every push or manual `workflow_dispatch` triggers `.github/workflows/build-apk.yml`:
1. Open the repository **Actions** tab on GitHub.
2. Select the latest **Build ARDROID Debug APK** run and download the **`ARDROID-debug-apk`** artifact (`app-debug.apk`), or check **Releases** for prerelease debug builds.
3. **In-Place Upgrade Compatibility**:
   - Consistent `applicationId`: `com.aistudio.ardroid.izvgxd`
   - Consistent debug signing keystore (`DEBUG_KEYSTORE_BASE64` secret or committed `debug.keystore.base64` with SHA-256 verified before upload)
   - Monotonically increasing CI `versionCode` (`100 + GITHUB_RUN_NUMBER`)
   - Note: If migrating from an older build signed with a different ephemeral key prior to keystore stabilization, one uninstall/reinstall is required; all subsequent debug builds signed with the repository keystore upgrade in place without erasing user projects or Room/DataStore workspace state.

---

## Toolchain Architecture & Android API 36 W^X Investigation

### Root Cause of `filesDir` Execution Failures
1. **SELinux W^X (`targetSdk >= 29`, including API 36)**: Android's `untrusted_app` SELinux domain denies `execve()` (`EACCES`, errno 13) for files labeled `app_data_file` (`context.filesDir`, `context.cacheDir`), even when `chmod 0755` succeeds.
2. **ABI & Dynamic Linker Mismatch in Upstream Archives**: Official `package_index.json` tool downloads target desktop Linux (`aarch64-linux-gnu` glibc, `PT_INTERP=/lib/ld-linux-aarch64.so.1`) rather than Android Bionic (`/system/bin/linker64`).
3. **Google Play Integrity Policy**: Play Store apps must not download and execute external `.so` or native binaries at runtime; native binaries must reside in the signed APK/AAB (or Play Feature Delivery modules).

### ARDROID's Android-Compatible Native Compiler Architecture
- **NDK Bionic PIE Executables Packaged as `jniLibs/<abi>/lib<tool>.so`**:
  - Compiled with Android NDK (`-fPIE -pie -static-libstdc++ -Wl,-z,max-page-size=16384`) producing `ET_DYN` Position-Independent Executables with `PT_INTERP=/system/bin/linker64` and 16 KB (`0x4000`) segment alignment.
  - Packaged with `useLegacyPackaging = true` (`android:extractNativeLibs="true"`), so Android PackageManager extracts them into `context.applicationInfo.nativeLibraryDir` (read-only `apk_data_file`, executable by `untrusted_app`).
- **ESP32 Xtensa & RISC-V Bionic Pipeline (`.github/workflows/build-esp32-bionic-toolchain.yml`)**:
  - Builds Canadian-cross Bionic PIE toolchains for both `xtensa-esp-elf` (`ESP32`/`S2`/`S3`) and `riscv32-esp-elf` (`ESP32-C3`/`C6`), plus executable-free `*-sysroot` archives (`include/` + `.a` + `crt*.o`) kept in app storage.
  - When flat `jniLibs` packaging splits `cc1`/`cc1plus`/`as`/`ld` into `lib*_cc1plus.so` / `lib*_as.so` / `lib*_ld.so`, `CompilerEngine` executes `cc1`/`cc1plus -> as -> ld` directly and feeds discovered sysroot headers/CRT + ESP-IDF chip SDK archives (`esp32*-libs`), followed by native C++20 ELF-to-BIN `0xE9` image generation.
- **ARDROID Built-In Compiler PoC (`libardroid_avrcc.so`)**:
  - Cross-compiled automatically during Gradle builds (`compileNativePieExecutables`) for `arm64-v8a`, `armeabi-v7a`, and `x86_64`, generating real ATmega328P/2560/32U4 `.hex` and RP2040/RP2350 `.uf2` locally.
- **In-Process JNI Engine (`libardroid_native.so`)**:
  - C++20 sketch preprocessor, Intel HEX / UF2 codecs, ESP32 `0xE9` ELF-to-BIN builder, syntax lexer, and ELF64/execve probe run in-process without spawning `execve()`.

---

## USB Upload Instructions

1. Connect your microcontroller via a USB OTG cable/adapter.
2. Open **Serial** or **Editor** and tap the USB device chip to grant Android USB Host permission (or tap **Grant & Connect**).
3. For **Arduino Uno / Nano / Mega / Leonardo**, select the compiled `.hex` build and tap **Upload** (STK500v1 / STK500v2 / AVR109).
4. For **ESP32 / S2 / S3 / C3 / C6**, tap **Upload** (uses `esptool` SLIP ROM bootloader; hold `BOOT` if your board lacks auto-reset).
5. For **Raspberry Pi Pico / Pico 2**, hold `BOOTSEL` while connecting (or use 1200bps CDC touch), tap **Upload**, and select the mounted `RPI-RP2` / `RP2350` volume in Android's folder picker.

---

## License & Contributing

- **Source Code License**: [MIT License](LICENSE) *(applies exclusively to original ARDROID source code authored in this repository)*
- **Third-Party Notices**: [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) *(documents bundled SIL OFL 1.1 fonts, Apache-2.0 / 0BSD / EPL-1.0 / MIT dependencies, and external user-downloaded GPL / LGPL / Apache-2.0 / BSD compilers, SDKs, and board cores)*
- **Contributing Guide**: [CONTRIBUTING.md](CONTRIBUTING.md)

