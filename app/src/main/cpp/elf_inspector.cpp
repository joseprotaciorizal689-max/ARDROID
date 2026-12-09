#include "ardroid_native.h"
#include <cstdio>
#include <cstring>
#include <sstream>
#include <vector>

namespace ardroid {

ElfInspectionResult inspectElfBinary(const std::string& filePath) {
    ElfInspectionResult res;
    FILE* f = std::fopen(filePath.c_str(), "rb");
    if (!f) {
        res.summary = "Cannot open binary: " + filePath;
        return res;
    }

    uint8_t ident[64]{};
    size_t n = std::fread(ident, 1, sizeof(ident), f);
    if (n < 52 || ident[0] != 0x7F || ident[1] != 'E' || ident[2] != 'L' || ident[3] != 'F') {
        std::fclose(f);
        res.summary = "Not a valid ELF executable";
        return res;
    }

    res.validElf = true;
    res.elfClass = ident[4]; // 1 = ELF32, 2 = ELF64
    uint16_t eType = static_cast<uint16_t>(ident[16] | (ident[17] << 8));
    res.machine = static_cast<uint16_t>(ident[18] | (ident[19] << 8));
    uint64_t eEntry = 0;
    uint64_t maxLoadAlign = 0;

    if (res.elfClass == 2 && n >= 64) {
        std::memcpy(&eEntry, ident + 24, sizeof(uint64_t));
        uint64_t phoff = 0;
        std::memcpy(&phoff, ident + 32, sizeof(uint64_t));
        uint16_t phentsize = static_cast<uint16_t>(ident[54] | (ident[55] << 8));
        uint16_t phnum = static_cast<uint16_t>(ident[56] | (ident[57] << 8));

        if (phoff > 0 && phentsize >= 56 && phnum > 0 && phnum < 64) {
            for (uint16_t i = 0; i < phnum; ++i) {
                uint8_t phdr[56]{};
                if (std::fseek(f, static_cast<long>(phoff + static_cast<uint64_t>(i) * phentsize), SEEK_SET) != 0) break;
                if (std::fread(phdr, 1, 56, f) != 56) break;
                uint32_t pType = static_cast<uint32_t>(phdr[0] | (phdr[1] << 8) | (phdr[2] << 16) | (phdr[3] << 24));
                if (pType == 1 /* PT_LOAD */) {
                    uint64_t pAlign = 0;
                    std::memcpy(&pAlign, phdr + 48, 8);
                    if (pAlign > maxLoadAlign) maxLoadAlign = pAlign;
                } else if (pType == 3 /* PT_INTERP */) {
                    uint64_t pOffset = 0, pFileSz = 0;
                    std::memcpy(&pOffset, phdr + 8, 8);
                    std::memcpy(&pFileSz, phdr + 32, 8);
                    if (pFileSz > 0 && pFileSz < 512) {
                        std::vector<char> interpBuf(pFileSz, '\0');
                        if (std::fseek(f, static_cast<long>(pOffset), SEEK_SET) == 0 &&
                            std::fread(interpBuf.data(), 1, pFileSz, f) == pFileSz) {
                            res.interpreter = std::string(interpBuf.data());
                        }
                    }
                }
            }
        }
    } else if (res.elfClass == 1 && n >= 52) {
        uint32_t entry32 = 0, phoff32 = 0;
        std::memcpy(&entry32, ident + 24, 4);
        std::memcpy(&phoff32, ident + 28, 4);
        eEntry = entry32;
        uint16_t phentsize = static_cast<uint16_t>(ident[42] | (ident[43] << 8));
        uint16_t phnum = static_cast<uint16_t>(ident[44] | (ident[45] << 8));
        if (phoff32 > 0 && phentsize >= 32 && phnum > 0 && phnum < 64) {
            for (uint16_t i = 0; i < phnum; ++i) {
                uint8_t phdr[32]{};
                if (std::fseek(f, static_cast<long>(phoff32 + static_cast<uint32_t>(i) * phentsize), SEEK_SET) != 0) break;
                if (std::fread(phdr, 1, 32, f) != 32) break;
                uint32_t pType = static_cast<uint32_t>(phdr[0] | (phdr[1] << 8) | (phdr[2] << 16) | (phdr[3] << 24));
                if (pType == 1) {
                    uint32_t pAlign = 0;
                    std::memcpy(&pAlign, phdr + 28, 4);
                    if (pAlign > maxLoadAlign) maxLoadAlign = pAlign;
                } else if (pType == 3) {
                    uint32_t pOffset = 0, pFileSz = 0;
                    std::memcpy(&pOffset, phdr + 4, 4);
                    std::memcpy(&pFileSz, phdr + 16, 4);
                    if (pFileSz > 0 && pFileSz < 512) {
                        std::vector<char> interpBuf(pFileSz, '\0');
                        if (std::fseek(f, static_cast<long>(pOffset), SEEK_SET) == 0 &&
                            std::fread(interpBuf.data(), 1, pFileSz, f) == pFileSz) {
                            res.interpreter = std::string(interpBuf.data());
                        }
                    }
                }
            }
        }
    }
    std::fclose(f);

    bool isAndroidLinker = res.interpreter.find("/system/bin/linker") != std::string::npos;
    bool isArm64 = res.machine == 0xB7;
    bool is64BitTarget = isArm64 || res.machine == 0x3E;
    bool isPieOrShared = (eType == 3 /* ET_DYN */);
    bool hasValidPageAlign = !is64BitTarget || maxLoadAlign == 0 || maxLoadAlign >= 16384;
    res.isBionicCompatible = (isArm64 || res.machine == 0x3E || res.machine == 0x28) &&
                             isPieOrShared &&
                             hasValidPageAlign &&
                             (isAndroidLinker || res.interpreter.empty());

    std::string archName = "unknown";
    if (res.machine == 0xB7) archName = "AArch64";
    else if (res.machine == 0x3E) archName = "x86_64";
    else if (res.machine == 0x28) archName = "ARM32";
    else if (res.machine == 0xF3) archName = "RISC-V";
    else if (res.machine == 0x5E) archName = "Tensilica Xtensa";

    std::string typeStr = (eType == 3) ? (eEntry != 0 ? "ET_DYN(PIE)" : "ET_DYN(SO)")
                        : (eType == 2) ? "ET_EXEC(non-PIE)"
                        : "type=" + std::to_string(eType);

    std::ostringstream ss;
    ss << "ELF" << (res.elfClass == 2 ? "64 " : "32 ") << archName
       << " | " << typeStr;
    if (!res.interpreter.empty()) {
        ss << " | PT_INTERP=" << res.interpreter;
    } else {
        ss << " | no-PT_INTERP";
    }
    if (maxLoadAlign > 0) {
        ss << " | Align=" << (maxLoadAlign / 1024) << "KB";
    }
    res.summary = ss.str();
    return res;
}

} // namespace ardroid
