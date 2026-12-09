#!/usr/bin/env bash
set -euo pipefail

# Creates Android NDK Canadian-cross host wrappers for crosstool-NG (`CT_CANADIAN=y`,
# `CT_HOST=aarch64-linux-android`) and executes a preflight verification suite.
#
# Usage:
#   setup_ndk_host_wrappers.sh <ndk_toolchain_bin_dir> <android_api_level> [wrapper_bin_dir]

NDK_TOOLCHAIN="${1:?Missing NDK toolchain bin directory}"
API="${2:?Missing Android API level}"
WRAPPER_BIN_DIR="${3:-/tmp/ndk-ctng-host/bin}"

CLANG_C="${NDK_TOOLCHAIN}/aarch64-linux-android${API}-clang"
CLANG_CXX="${NDK_TOOLCHAIN}/aarch64-linux-android${API}-clang++"
READELF="${NDK_TOOLCHAIN}/llvm-readelf"

if [ ! -x "$CLANG_C" ] || [ ! -x "$CLANG_CXX" ]; then
  echo "::error::Missing Android NDK clang wrappers for API ${API} under ${NDK_TOOLCHAIN}" >&2
  exit 1
fi

mkdir -p "$WRAPPER_BIN_DIR"

cat > "${WRAPPER_BIN_DIR}/aarch64-linux-android-gcc" <<EOF
#!/usr/bin/env bash
ARGS=()
IS_SHARED=0
for a in "\$@"; do
  if [ "\$a" = "-shared" ] || [ "\$a" = "-r" ]; then
    IS_SHARED=1
  fi
done
for a in "\$@"; do
  if [ "\$IS_SHARED" -eq 1 ] && [ "\$a" = "-pie" ]; then
    continue
  fi
  ARGS+=("\$a")
done
exec "${CLANG_C}" "\${ARGS[@]}"
EOF

cat > "${WRAPPER_BIN_DIR}/aarch64-linux-android-g++" <<EOF
#!/usr/bin/env bash
ARGS=()
IS_SHARED=0
for a in "\$@"; do
  if [ "\$a" = "-shared" ] || [ "\$a" = "-r" ]; then
    IS_SHARED=1
  fi
done
for a in "\$@"; do
  if [ "\$IS_SHARED" -eq 1 ] && [ "\$a" = "-pie" ]; then
    continue
  fi
  ARGS+=("\$a")
done
exec "${CLANG_CXX}" "\${ARGS[@]}"
EOF

# GNU `as` replacement powered by Clang's integrated assembler (NOT `llvm-as`, which only
# assembles LLVM IR bitcode). Translates GNU assembler options used by crosstool-NG,
# autotools, GMP, MPFR, Binutils, and GCC into AArch64 Android Clang driver flags.
cat > "${WRAPPER_BIN_DIR}/aarch64-linux-android-as" <<EOF
#!/usr/bin/env bash
set -euo pipefail

ARGS=()
HAS_INPUT=0
HAS_OUT=0
HAS_VERBOSE=0
EXPECT_VAL=0

for a in "\$@"; do
  if [ "\$EXPECT_VAL" -eq 1 ]; then
    ARGS+=("\$a")
    EXPECT_VAL=0
    continue
  fi
  case "\$a" in
    --version|-version|-V)
      exec "${CLANG_C}" --version
      ;;
    --help|-help)
      exec "${CLANG_C}" --help
      ;;
    -v)
      HAS_VERBOSE=1
      ARGS+=("-v")
      ;;
    -o|-I)
      [ "\$a" = "-o" ] && HAS_OUT=1
      ARGS+=("\$a")
      EXPECT_VAL=1
      ;;
    -o*)
      HAS_OUT=1
      ARGS+=("\$a")
      ;;
    -I*|-g|-g0|-gdwarf-2|-gdwarf-3|-gdwarf-4|-gdwarf-5|-march=*|-mcpu=*|-mabi=*)
      ARGS+=("\$a")
      ;;
    --gdwarf-2|--gdwarf-3|--gdwarf-4|--gdwarf-5)
      ARGS+=("\${a#-}")
      ;;
    --noexecstack|-noexecstack)
      ARGS+=("-Wa,--noexecstack")
      ;;
    --execstack|-execstack)
      ARGS+=("-Wa,--execstack")
      ;;
    --fatal-warnings)
      ARGS+=("-Wa,--fatal-warnings")
      ;;
    --no-warn|-W)
      ARGS+=("-w")
      ;;
    -KPIC)
      ARGS+=("-fPIC")
      ;;
    -EL|-Qy|-qn|-D)
      # Little-endian AArch64 is already default; GNU as -D enables assembler debug noise
      ;;
    -)
      HAS_INPUT=1
      ARGS+=("-")
      ;;
    -*)
      ARGS+=("-Wa,\$a")
      ;;
    *)
      HAS_INPUT=1
      ARGS+=("\$a")
      ;;
  esac
done

if [ "\$HAS_INPUT" -eq 0 ] && [ "\$HAS_VERBOSE" -eq 1 ] && [ "\$HAS_OUT" -eq 0 ]; then
  exec "${CLANG_C}" --version
fi

CMD=("${CLANG_C}" "-c" "-x" "assembler")
if [ "\$HAS_OUT" -eq 0 ]; then
  CMD+=("-o" "a.out")
fi
CMD+=("\${ARGS[@]}")
if [ "\$HAS_INPUT" -eq 0 ]; then
  CMD+=("-")
fi
exec "\${CMD[@]}"
EOF

chmod +x \
  "${WRAPPER_BIN_DIR}/aarch64-linux-android-gcc" \
  "${WRAPPER_BIN_DIR}/aarch64-linux-android-g++" \
  "${WRAPPER_BIN_DIR}/aarch64-linux-android-as"

ln -sf "${WRAPPER_BIN_DIR}/aarch64-linux-android-gcc" "${WRAPPER_BIN_DIR}/aarch64-linux-android-cc"
ln -sf "${WRAPPER_BIN_DIR}/aarch64-linux-android-g++" "${WRAPPER_BIN_DIR}/aarch64-linux-android-c++"

for tool in ar ranlib nm objcopy objdump readelf strip strings; do
  if [ ! -e "${NDK_TOOLCHAIN}/llvm-${tool}" ]; then
    echo "::error::Missing NDK LLVM binutil: ${NDK_TOOLCHAIN}/llvm-${tool}" >&2
    exit 1
  fi
  ln -sf "${NDK_TOOLCHAIN}/llvm-${tool}" "${WRAPPER_BIN_DIR}/aarch64-linux-android-${tool}"
done

if [ ! -e "${NDK_TOOLCHAIN}/ld.lld" ]; then
  echo "::error::Missing NDK LLD linker: ${NDK_TOOLCHAIN}/ld.lld" >&2
  exit 1
fi
ln -sf "${NDK_TOOLCHAIN}/ld.lld" "${WRAPPER_BIN_DIR}/aarch64-linux-android-ld"

# ---- Preflight Verification ----
for req in ar as gcc g++ cc c++ ld nm objcopy objdump ranlib readelf strip strings; do
  TOOL_PATH="${WRAPPER_BIN_DIR}/aarch64-linux-android-${req}"
  if [ ! -x "$TOOL_PATH" ]; then
    echo "::error::Missing required host wrapper/tool: $TOOL_PATH" >&2
    exit 1
  fi
done

if [ -L "${WRAPPER_BIN_DIR}/aarch64-linux-android-as" ] && readlink -f "${WRAPPER_BIN_DIR}/aarch64-linux-android-as" | grep -q "llvm-as"; then
  echo "::error::aarch64-linux-android-as must NOT point to llvm-as" >&2
  exit 1
fi

TMP_PREFLIGHT="$(mktemp -d)"
trap 'rm -rf "$TMP_PREFLIGHT"' EXIT

"${WRAPPER_BIN_DIR}/aarch64-linux-android-as" --version >/dev/null

cat > "$TMP_PREFLIGHT/probe.s" <<'ASM'
.text
.global ardroid_asm_probe
.type ardroid_asm_probe, %function
ardroid_asm_probe:
    mov w0, #42
    ret
ASM

# 1. File input with GNU as flags (--noexecstack, -EL, -o)
"${WRAPPER_BIN_DIR}/aarch64-linux-android-as" --noexecstack -EL -o "$TMP_PREFLIGHT/probe.o" "$TMP_PREFLIGHT/probe.s"
"$READELF" -h "$TMP_PREFLIGHT/probe.o" | grep -q "Type:.*REL"
"$READELF" -h "$TMP_PREFLIGHT/probe.o" | grep -q "Machine:.*AArch64"

# 2. Stdin assembly mode (no input filename argument)
"${WRAPPER_BIN_DIR}/aarch64-linux-android-as" -o "$TMP_PREFLIGHT/probe_stdin.o" < "$TMP_PREFLIGHT/probe.s"
"$READELF" -h "$TMP_PREFLIGHT/probe_stdin.o" | grep -q "Machine:.*AArch64"

# 3. Link assembled .o + C main into Bionic PIE executable
cat > "$TMP_PREFLIGHT/main.c" <<'CSRC'
extern int ardroid_asm_probe(void);
int main(void) { return ardroid_asm_probe() == 42 ? 0 : 1; }
CSRC
"${WRAPPER_BIN_DIR}/aarch64-linux-android-gcc" -fPIE -O2 -c "$TMP_PREFLIGHT/main.c" -o "$TMP_PREFLIGHT/main.o"
"${WRAPPER_BIN_DIR}/aarch64-linux-android-gcc" -pie -Wl,-z,max-page-size=16384 "$TMP_PREFLIGHT/main.o" "$TMP_PREFLIGHT/probe.o" -o "$TMP_PREFLIGHT/probe_exe"
"$READELF" -h -l "$TMP_PREFLIGHT/probe_exe" > "$TMP_PREFLIGHT/exe_elf.txt"
grep -q "Type:.*DYN" "$TMP_PREFLIGHT/exe_elf.txt"
grep -q "Machine:.*AArch64" "$TMP_PREFLIGHT/exe_elf.txt"
grep -q "/system/bin/linker64" "$TMP_PREFLIGHT/exe_elf.txt"
grep -q "LOAD.*0x4000" "$TMP_PREFLIGHT/exe_elf.txt"

echo "PREFLIGHT PASSED: Android NDK API ${API} wrappers & Clang integrated assembler verified (${WRAPPER_BIN_DIR})."
