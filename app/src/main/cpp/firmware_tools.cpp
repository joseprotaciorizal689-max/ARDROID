#include "ardroid_native.h"
#include <algorithm>
#include <cstdio>
#include <cstring>
#include <sstream>

namespace ardroid {

namespace {

int hexNibble(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

bool parseHexByte(const std::string& s, size_t pos, uint8_t& out) {
    if (pos + 1 >= s.size()) return false;
    int hi = hexNibble(s[pos]);
    int lo = hexNibble(s[pos + 1]);
    if (hi < 0 || lo < 0) return false;
    out = static_cast<uint8_t>((hi << 4) | lo);
    return true;
}

uint32_t readU32LE(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

void writeU32LE(uint8_t* p, uint32_t v) {
    p[0] = static_cast<uint8_t>(v & 0xFF);
    p[1] = static_cast<uint8_t>((v >> 8) & 0xFF);
    p[2] = static_cast<uint8_t>((v >> 16) & 0xFF);
    p[3] = static_cast<uint8_t>((v >> 24) & 0xFF);
}

} // namespace

HexParseResult parseIntelHex(const std::string& hexContent) {
    HexParseResult res;
    std::istringstream iss(hexContent);
    std::string line;
    uint32_t upperAddress = 0;
    uint32_t segmentAddress = 0;
    bool sawEof = false;
    uint32_t lineNo = 0;

    std::vector<std::pair<uint32_t, std::vector<uint8_t>>> chunks;

    while (std::getline(iss, line)) {
        lineNo++;
        while (!line.empty() && (line.back() == '\r' || line.back() == ' ' || line.back() == '\t')) {
            line.pop_back();
        }
        if (line.empty()) continue;
        if (line[0] != ':') {
            res.errorMessage = "Line " + std::to_string(lineNo) + ": missing ':' record start";
            return res;
        }
        if (line.size() < 11 || ((line.size() - 1) % 2 != 0)) {
            res.errorMessage = "Line " + std::to_string(lineNo) + ": invalid record length";
            return res;
        }
        uint8_t byteCount = 0, addrHi = 0, addrLo = 0, recType = 0;
        if (!parseHexByte(line, 1, byteCount) ||
            !parseHexByte(line, 3, addrHi) ||
            !parseHexByte(line, 5, addrLo) ||
            !parseHexByte(line, 7, recType)) {
            res.errorMessage = "Line " + std::to_string(lineNo) + ": invalid hex header";
            return res;
        }
        size_t expectedChars = 1 + (static_cast<size_t>(byteCount) + 5) * 2;
        if (line.size() != expectedChars) {
            res.errorMessage = "Line " + std::to_string(lineNo) + ": byte count mismatch";
            return res;
        }

        uint8_t sum = static_cast<uint8_t>(byteCount + addrHi + addrLo + recType);
        std::vector<uint8_t> payload(byteCount);
        for (uint8_t i = 0; i < byteCount; ++i) {
            uint8_t b = 0;
            if (!parseHexByte(line, 9 + i * 2, b)) {
                res.errorMessage = "Line " + std::to_string(lineNo) + ": invalid payload hex";
                return res;
            }
            payload[i] = b;
            sum = static_cast<uint8_t>(sum + b);
        }
        uint8_t checksum = 0;
        if (!parseHexByte(line, 9 + byteCount * 2, checksum)) {
            res.errorMessage = "Line " + std::to_string(lineNo) + ": invalid checksum hex";
            return res;
        }
        uint8_t expectedChecksum = static_cast<uint8_t>((~sum + 1) & 0xFF);
        if (checksum != expectedChecksum) {
            res.errorMessage = "Line " + std::to_string(lineNo) + ": checksum mismatch";
            return res;
        }

        uint16_t addr16 = static_cast<uint16_t>((addrHi << 8) | addrLo);
        switch (recType) {
            case 0x00: { // Data
                uint32_t absAddr = upperAddress + segmentAddress + addr16;
                if (byteCount > 0) {
                    if (res.dataBytes == 0) {
                        res.minAddress = absAddr;
                        res.maxAddress = absAddr + byteCount;
                    } else {
                        res.minAddress = std::min(res.minAddress, absAddr);
                        res.maxAddress = std::max(res.maxAddress, absAddr + byteCount);
                    }
                    res.dataBytes += byteCount;
                    chunks.emplace_back(absAddr, std::move(payload));
                }
                break;
            }
            case 0x01: // EOF
                sawEof = true;
                break;
            case 0x02: // Extended Segment Address
                if (byteCount != 2) {
                    res.errorMessage = "Line " + std::to_string(lineNo) + ": invalid type 02 length";
                    return res;
                }
                segmentAddress = (static_cast<uint32_t>(payload[0]) << 8 | payload[1]) << 4;
                upperAddress = 0;
                break;
            case 0x04: // Extended Linear Address
                if (byteCount != 2) {
                    res.errorMessage = "Line " + std::to_string(lineNo) + ": invalid type 04 length";
                    return res;
                }
                upperAddress = (static_cast<uint32_t>(payload[0]) << 8 | payload[1]) << 16;
                segmentAddress = 0;
                break;
            case 0x03:
            case 0x05:
                break;
            default:
                res.errorMessage = "Line " + std::to_string(lineNo) + ": unsupported record type";
                return res;
        }
    }

    if (!sawEof) {
        res.errorMessage = "Missing Intel HEX EOF record (:00000001FF)";
        return res;
    }

    if (res.dataBytes > 0 && res.maxAddress > res.minAddress) {
        uint64_t span = static_cast<uint64_t>(res.maxAddress) - res.minAddress;
        if (span <= 16ULL * 1024ULL * 1024ULL) {
            res.binary.assign(static_cast<size_t>(span), 0xFF);
            for (const auto& [addr, bytes] : chunks) {
                size_t offset = static_cast<size_t>(addr - res.minAddress);
                std::memcpy(res.binary.data() + offset, bytes.data(), bytes.size());
            }
        }
    }

    res.valid = true;
    return res;
}

std::string generateIntelHex(const std::vector<uint8_t>& binary, uint32_t baseAddress) {
    std::ostringstream out;
    uint32_t lastUpper = 0xFFFFFFFFu;
    char buf[64];

    for (size_t offset = 0; offset < binary.size(); offset += 16) {
        uint32_t addr = baseAddress + static_cast<uint32_t>(offset);
        uint32_t upper = (addr >> 16) & 0xFFFFu;
        if (upper != lastUpper) {
            uint8_t hi = static_cast<uint8_t>((upper >> 8) & 0xFF);
            uint8_t lo = static_cast<uint8_t>(upper & 0xFF);
            uint8_t sum = static_cast<uint8_t>(0x02 + 0x04 + hi + lo);
            uint8_t cksum = static_cast<uint8_t>((~sum + 1) & 0xFF);
            std::snprintf(buf, sizeof(buf), ":02000004%02X%02X%02X\n", hi, lo, cksum);
            out << buf;
            lastUpper = upper;
        }
        uint8_t count = static_cast<uint8_t>(std::min<size_t>(16, binary.size() - offset));
        uint8_t aHi = static_cast<uint8_t>((addr >> 8) & 0xFF);
        uint8_t aLo = static_cast<uint8_t>(addr & 0xFF);
        uint8_t sum = static_cast<uint8_t>(count + aHi + aLo);
        std::snprintf(buf, sizeof(buf), ":%02X%02X%02X00", count, aHi, aLo);
        out << buf;
        for (uint8_t i = 0; i < count; ++i) {
            uint8_t b = binary[offset + i];
            sum = static_cast<uint8_t>(sum + b);
            std::snprintf(buf, sizeof(buf), "%02X", b);
            out << buf;
        }
        uint8_t cksum = static_cast<uint8_t>((~sum + 1) & 0xFF);
        std::snprintf(buf, sizeof(buf), "%02X\n", cksum);
        out << buf;
    }
    out << ":00000001FF\n";
    return out.str();
}

Uf2BuildResult buildUf2FromBinary(
    const std::vector<uint8_t>& binary,
    uint32_t baseAddress,
    uint32_t familyId
) {
    Uf2BuildResult res;
    if (binary.empty()) {
        res.errorMessage = "Cannot build UF2 from empty binary";
        return res;
    }
    constexpr uint32_t UF2_MAGIC_START0 = 0x0A324655u;
    constexpr uint32_t UF2_MAGIC_START1 = 0x9E5D5157u;
    constexpr uint32_t UF2_MAGIC_END    = 0x0AB16F30u;
    constexpr uint32_t UF2_FLAG_FAMILY  = 0x00002000u;
    constexpr uint32_t PAYLOAD_PER_BLK  = 256u;

    uint32_t numBlocks = static_cast<uint32_t>((binary.size() + PAYLOAD_PER_BLK - 1) / PAYLOAD_PER_BLK);
    res.uf2Data.assign(static_cast<size_t>(numBlocks) * 512u, 0);

    for (uint32_t blk = 0; blk < numBlocks; ++blk) {
        size_t srcOff = static_cast<size_t>(blk) * PAYLOAD_PER_BLK;
        uint32_t chunkLen = static_cast<uint32_t>(std::min<size_t>(PAYLOAD_PER_BLK, binary.size() - srcOff));
        uint8_t* dst = res.uf2Data.data() + static_cast<size_t>(blk) * 512u;

        writeU32LE(dst + 0, UF2_MAGIC_START0);
        writeU32LE(dst + 4, UF2_MAGIC_START1);
        writeU32LE(dst + 8, UF2_FLAG_FAMILY);
        writeU32LE(dst + 12, baseAddress + static_cast<uint32_t>(srcOff));
        writeU32LE(dst + 16, PAYLOAD_PER_BLK);
        writeU32LE(dst + 20, blk);
        writeU32LE(dst + 24, numBlocks);
        writeU32LE(dst + 28, familyId);
        std::memcpy(dst + 32, binary.data() + srcOff, chunkLen);
        writeU32LE(dst + 508, UF2_MAGIC_END);
    }

    res.valid = true;
    res.blockCount = numBlocks;
    res.payloadBytes = static_cast<uint32_t>(binary.size());
    return res;
}

Uf2VerifyResult verifyUf2Bytes(const std::vector<uint8_t>& uf2Data) {
    Uf2VerifyResult res;
    if (uf2Data.empty() || (uf2Data.size() % 512u) != 0) {
        res.errorMessage = "UF2 size must be a non-zero multiple of 512 bytes";
        return res;
    }
    uint32_t totalBlocks = static_cast<uint32_t>(uf2Data.size() / 512u);
    for (uint32_t i = 0; i < totalBlocks; ++i) {
        const uint8_t* blk = uf2Data.data() + static_cast<size_t>(i) * 512u;
        uint32_t m0 = readU32LE(blk + 0);
        uint32_t m1 = readU32LE(blk + 4);
        uint32_t flags = readU32LE(blk + 8);
        uint32_t targetAddr = readU32LE(blk + 12);
        uint32_t payloadSize = readU32LE(blk + 16);
        uint32_t blockNo = readU32LE(blk + 20);
        uint32_t numBlocks = readU32LE(blk + 24);
        uint32_t fam = readU32LE(blk + 28);
        uint32_t mEnd = readU32LE(blk + 508);

        if (m0 != 0x0A324655u || m1 != 0x9E5D5157u || mEnd != 0x0AB16F30u) {
            res.errorMessage = "Invalid UF2 magic at block " + std::to_string(i);
            return res;
        }
        if (blockNo != i || numBlocks != totalBlocks) {
            res.errorMessage = "UF2 block sequence mismatch at block " + std::to_string(i);
            return res;
        }
        if (payloadSize > 476u) {
            res.errorMessage = "UF2 payloadSize > 476 at block " + std::to_string(i);
            return res;
        }
        if (i == 0) {
            res.baseAddress = targetAddr;
            if ((flags & 0x00002000u) != 0) {
                res.familyId = fam;
            }
        }
        res.payloadBytes += payloadSize;
    }
    res.valid = true;
    res.blockCount = totalBlocks;
    return res;
}

EspImageInfo inspectEspImage(const std::vector<uint8_t>& image) {
    EspImageInfo info;
    if (image.size() < 24) {
        info.errorMessage = "ESP image too small (< 24 bytes)";
        return info;
    }
    info.magic = image[0];
    if (info.magic != 0xE9) {
        info.errorMessage = "Invalid ESP image magic byte (expected 0xE9)";
        return info;
    }
    info.segmentCount = image[1];
    info.flashMode = image[2];
    info.flashSize = static_cast<uint8_t>((image[3] >> 4) & 0x0F);
    info.flashFreq = static_cast<uint8_t>(image[3] & 0x0F);
    info.entryPoint = readU32LE(image.data() + 4);
    info.valid = true;
    return info;
}

namespace {

void sha256Compute(const uint8_t* data, size_t len, uint8_t outDigest[32]) {
    static constexpr uint32_t k[64] = {
        0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
        0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u, 0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
        0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
        0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
        0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
        0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
        0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
        0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u
    };
    auto rotr = [](uint32_t x, uint32_t n) -> uint32_t { return (x >> n) | (x << (32u - n)); };
    uint32_t h[8] = {
        0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
        0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u
    };

    uint64_t totalBits = static_cast<uint64_t>(len) * 8ULL;
    size_t paddedLen = ((len + 9 + 63) / 64) * 64;
    std::vector<uint8_t> buf(paddedLen, 0);
    if (len > 0) std::memcpy(buf.data(), data, len);
    buf[len] = 0x80;
    for (int i = 0; i < 8; ++i) {
        buf[paddedLen - 1 - i] = static_cast<uint8_t>((totalBits >> (i * 8)) & 0xFF);
    }

    for (size_t off = 0; off < paddedLen; off += 64) {
        uint32_t w[64]{};
        for (int i = 0; i < 16; ++i) {
            w[i] = (static_cast<uint32_t>(buf[off + i * 4]) << 24) |
                   (static_cast<uint32_t>(buf[off + i * 4 + 1]) << 16) |
                   (static_cast<uint32_t>(buf[off + i * 4 + 2]) << 8) |
                   static_cast<uint32_t>(buf[off + i * 4 + 3]);
        }
        for (int i = 16; i < 64; ++i) {
            uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
            uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint32_t a = h[0], b = h[1], c = h[2], d = h[3];
        uint32_t e = h[4], f = h[5], g = h[6], hh = h[7];
        for (int i = 0; i < 64; ++i) {
            uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            uint32_t ch = (e & f) ^ ((~e) & g);
            uint32_t t1 = hh + S1 + ch + k[i] + w[i];
            uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            uint32_t t2 = S0 + maj;
            hh = g; g = f; f = e; e = d + t1;
            d = c; c = b; b = a; a = t1 + t2;
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d;
        h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
    }

    for (int i = 0; i < 8; ++i) {
        outDigest[i * 4 + 0] = static_cast<uint8_t>((h[i] >> 24) & 0xFF);
        outDigest[i * 4 + 1] = static_cast<uint8_t>((h[i] >> 16) & 0xFF);
        outDigest[i * 4 + 2] = static_cast<uint8_t>((h[i] >> 8) & 0xFF);
        outDigest[i * 4 + 3] = static_cast<uint8_t>(h[i] & 0xFF);
    }
}

uint16_t readU16LE(const uint8_t* p) {
    return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

bool isFlashDromAddr(uint16_t chipId, uint32_t addr) {
    switch (chipId) {
        case 0x0000: return addr >= 0x3F400000u && addr < 0x3F800000u; // ESP32
        case 0x0002: return addr >= 0x3F000000u && addr < 0x3F400000u; // ESP32-S2
        case 0x0005: return addr >= 0x3C000000u && addr < 0x3C800000u; // ESP32-C3
        case 0x0009: return addr >= 0x3C000000u && addr < 0x3E000000u; // ESP32-S3
        case 0x000D: // ESP32-C6
        case 0x0010: return addr >= 0x42000000u && addr < 0x42800000u;
        default: return addr >= 0x3C000000u && addr < 0x3E000000u;
    }
}

bool isFlashIromAddr(uint16_t chipId, uint32_t addr) {
    switch (chipId) {
        case 0x0000: return addr >= 0x400D0000u && addr < 0x40400000u; // ESP32
        case 0x0002: return addr >= 0x40080000u && addr < 0x40800000u; // ESP32-S2
        case 0x0005: return addr >= 0x42000000u && addr < 0x42800000u; // ESP32-C3
        case 0x0009: return addr >= 0x42000000u && addr < 0x44000000u; // ESP32-S3
        case 0x000D: // ESP32-C6
        case 0x0010: return addr >= 0x42000000u && addr < 0x43000000u;
        default: return addr >= 0x42000000u && addr < 0x44000000u;
    }
}

bool isFlashMappedAddr(uint16_t chipId, uint32_t addr) {
    return isFlashDromAddr(chipId, addr) || isFlashIromAddr(chipId, addr);
}

struct ElfSegmentChunk {
    uint32_t vaddr = 0;
    std::vector<uint8_t> data;
    bool isDrom = false;
    bool isIrom = false;
};

} // namespace

EspImageBuildResult buildEspImageFromElf(
    const std::string& elfFilePath,
    const std::string& outBinPath,
    uint16_t chipId,
    uint8_t flashMode,
    uint8_t flashSizeCode,
    uint8_t flashFreqCode,
    int32_t elfSha256Offset
) {
    EspImageBuildResult res;
    FILE* f = std::fopen(elfFilePath.c_str(), "rb");
    if (!f) {
        res.errorMessage = "Cannot open ELF file: " + elfFilePath;
        return res;
    }
    if (std::fseek(f, 0, SEEK_END) != 0) {
        std::fclose(f);
        res.errorMessage = "Failed to seek ELF file";
        return res;
    }
    long fsize = std::ftell(f);
    if (fsize < 52 || fsize > 64L * 1024L * 1024L) {
        std::fclose(f);
        res.errorMessage = "Invalid ELF file size";
        return res;
    }
    std::fseek(f, 0, SEEK_SET);
    std::vector<uint8_t> elfBytes(static_cast<size_t>(fsize));
    if (std::fread(elfBytes.data(), 1, elfBytes.size(), f) != elfBytes.size()) {
        std::fclose(f);
        res.errorMessage = "Failed to read ELF file";
        return res;
    }
    std::fclose(f);

    if (elfBytes[0] != 0x7F || elfBytes[1] != 'E' || elfBytes[2] != 'L' || elfBytes[3] != 'F' || elfBytes[4] != 1) {
        res.errorMessage = "Not a valid ELF32 binary";
        return res;
    }
    uint16_t eMachine = readU16LE(elfBytes.data() + 18);
    if (eMachine != 0x5Eu && eMachine != 0xF3u) {
        res.errorMessage = "Unsupported ELF machine for ESP image (expected Xtensa 0x5E or RISC-V 0xF3)";
        return res;
    }

    uint32_t eEntry = readU32LE(elfBytes.data() + 24);
    uint32_t eShoff = readU32LE(elfBytes.data() + 32);
    uint16_t eShentsize = readU16LE(elfBytes.data() + 46);
    uint16_t eShnum = readU16LE(elfBytes.data() + 48);

    if (eShoff == 0 || eShentsize < 40 || eShnum == 0 ||
        static_cast<uint64_t>(eShoff) + static_cast<uint64_t>(eShnum) * eShentsize > elfBytes.size()) {
        res.errorMessage = "Invalid ELF32 section header table";
        return res;
    }

    std::vector<ElfSegmentChunk> rawSections;
    for (uint16_t i = 0; i < eShnum; ++i) {
        const uint8_t* sh = elfBytes.data() + eShoff + static_cast<size_t>(i) * eShentsize;
        uint32_t shType = readU32LE(sh + 4);
        uint32_t shFlags = readU32LE(sh + 8);
        uint32_t shAddr = readU32LE(sh + 12);
        uint32_t shOffset = readU32LE(sh + 16);
        uint32_t shSize = readU32LE(sh + 20);
        // SHT_PROGBITS == 1, SHF_ALLOC == 2
        if (shType == 1 && (shFlags & 2u) != 0 && shSize > 0 && shAddr != 0) {
            if (static_cast<uint64_t>(shOffset) + shSize > elfBytes.size()) {
                res.errorMessage = "ELF section extends past EOF";
                return res;
            }
            ElfSegmentChunk seg;
            seg.vaddr = shAddr;
            seg.data.assign(elfBytes.begin() + shOffset, elfBytes.begin() + shOffset + shSize);
            seg.isDrom = isFlashDromAddr(chipId, shAddr);
            seg.isIrom = isFlashIromAddr(chipId, shAddr);
            rawSections.push_back(std::move(seg));
        }
    }

    if (rawSections.empty()) {
        res.errorMessage = "No loadable PROGBITS+ALLOC sections found in ELF";
        return res;
    }

    std::sort(rawSections.begin(), rawSections.end(), [](const ElfSegmentChunk& a, const ElfSegmentChunk& b) {
        return a.vaddr < b.vaddr;
    });

    // Merge adjacent sections in the same bank within 16 bytes
    std::vector<ElfSegmentChunk> merged;
    for (auto& sec : rawSections) {
        if (!merged.empty()) {
            auto& prev = merged.back();
            uint64_t prevEnd = static_cast<uint64_t>(prev.vaddr) + prev.data.size();
            bool sameKind = (prev.isDrom == sec.isDrom) && (prev.isIrom == sec.isIrom);
            if (sameKind && sec.vaddr >= prevEnd && (sec.vaddr - prevEnd) <= 16ULL) {
                size_t gap = static_cast<size_t>(sec.vaddr - prevEnd);
                prev.data.resize(prev.data.size() + gap, 0);
                prev.data.insert(prev.data.end(), sec.data.begin(), sec.data.end());
                continue;
            }
        }
        merged.push_back(std::move(sec));
    }

    // Pad each merged segment to 4-byte multiple and optionally patch esp_app_desc.app_elf_sha256.
    // Note: esptool's --elf-sha256-offset (typically 0xB0) is measured from byte 0 of the output .bin
    // file (24B esp_image_header_t + 8B segment header = 0x20 bytes before DROM payload start).
    uint8_t elfSha[32]{};
    sha256Compute(elfBytes.data(), elfBytes.size(), elfSha);
    for (auto& seg : merged) {
        while ((seg.data.size() % 4) != 0) {
            seg.data.push_back(0);
        }
        if (elfSha256Offset >= 0 && seg.isDrom && seg.data.size() >= 176 &&
            readU32LE(seg.data.data()) == 0xABCD5432u) {
            constexpr int32_t kImageAndSegHeaderBytes = 0x20;
            const size_t structOff = (elfSha256Offset >= kImageAndSegHeaderBytes)
                ? static_cast<size_t>(elfSha256Offset - kImageAndSegHeaderBytes)
                : static_cast<size_t>(elfSha256Offset);
            if (structOff + 32 <= seg.data.size()) {
                std::memcpy(seg.data.data() + structOff, elfSha, 32);
            }
        }
    }

    // Order segments: DROM (appdesc+rodata) first -> RAM segments -> IROM segments (and any remaining DROM)
    std::vector<ElfSegmentChunk> ordered;
    int primaryDromIdx = -1;
    for (size_t i = 0; i < merged.size(); ++i) {
        if (merged[i].isDrom) {
            primaryDromIdx = static_cast<int>(i);
            break;
        }
    }
    if (primaryDromIdx >= 0) {
        ordered.push_back(merged[primaryDromIdx]);
    }
    for (size_t i = 0; i < merged.size(); ++i) {
        if (static_cast<int>(i) == primaryDromIdx) continue;
        if (!merged[i].isDrom && !merged[i].isIrom) {
            ordered.push_back(merged[i]);
        }
    }
    for (size_t i = 0; i < merged.size(); ++i) {
        if (static_cast<int>(i) == primaryDromIdx) continue;
        if (merged[i].isDrom || merged[i].isIrom) {
            ordered.push_back(merged[i]);
        }
    }

    std::vector<uint8_t> out(24, 0);
    out[0] = 0xE9; // ESP_IMAGE_HEADER_MAGIC
    out[1] = 0;    // segment_count patched later
    out[2] = flashMode;
    out[3] = static_cast<uint8_t>(((flashSizeCode & 0x0F) << 4) | (flashFreqCode & 0x0F));
    writeU32LE(out.data() + 4, eEntry);
    out[8] = 0xEE; // wp_pin disabled
    out[12] = static_cast<uint8_t>(chipId & 0xFF);
    out[13] = static_cast<uint8_t>((chipId >> 8) & 0xFF);
    out[14] = 0;   // min_chip_rev
    out[15] = 0; out[16] = 0; // min_chip_rev_full = 0
    out[17] = 99; out[18] = 0; // max_chip_rev_full = 99
    out[23] = 1;   // hash_appended = 1

    uint8_t xorChecksum = 0xEF;
    uint32_t emittedSegs = 0;
    uint32_t flashBytes = 0;
    uint32_t ramBytes = 0;

    auto emitSegment = [&](uint32_t loadAddr, const std::vector<uint8_t>& payload) {
        uint8_t segHdr[8]{};
        writeU32LE(segHdr + 0, loadAddr);
        writeU32LE(segHdr + 4, static_cast<uint32_t>(payload.size()));
        out.insert(out.end(), segHdr, segHdr + 8);
        out.insert(out.end(), payload.begin(), payload.end());
        for (uint8_t b : payload) {
            xorChecksum ^= b;
        }
        emittedSegs++;
    };

    for (const auto& seg : ordered) {
        if (isFlashMappedAddr(chipId, seg.vaddr)) {
            uint32_t targetMod = seg.vaddr & 0xFFFFu;
            uint32_t nextDataMod = static_cast<uint32_t>((out.size() + 8) & 0xFFFFu);
            if (nextDataMod != targetMod) {
                uint32_t headerStartMod = static_cast<uint32_t>((out.size() + 16) & 0xFFFFu);
                uint32_t padLen = (targetMod >= headerStartMod)
                    ? (targetMod - headerStartMod)
                    : (0x10000u - headerStartMod + targetMod);
                std::vector<uint8_t> padBuf(padLen, 0);
                emitSegment(0x00000000u, padBuf);
                flashBytes += 8 + padLen;
            }
            flashBytes += 8 + static_cast<uint32_t>(seg.data.size());
        } else {
            ramBytes += static_cast<uint32_t>(seg.data.size());
        }
        emitSegment(seg.vaddr, seg.data);
    }

    if (emittedSegs == 0 || emittedSegs > 16) {
        res.errorMessage = "ESP image segment count out of range (" + std::to_string(emittedSegs) + ", max 16)";
        return res;
    }
    out[1] = static_cast<uint8_t>(emittedSegs);

    // Pad with zeros up to 16-byte boundary minus 1, then append XOR checksum byte
    while (((out.size() + 1) % 16) != 0) {
        out.push_back(0);
    }
    out.push_back(xorChecksum);

    // Append 32-byte SHA-256 simple hash
    uint8_t simpleHash[32]{};
    sha256Compute(out.data(), out.size(), simpleHash);
    out.insert(out.end(), simpleHash, simpleHash + 32);

    FILE* outF = std::fopen(outBinPath.c_str(), "wb");
    if (!outF) {
        res.errorMessage = "Cannot open output BIN file: " + outBinPath;
        return res;
    }
    size_t written = std::fwrite(out.data(), 1, out.size(), outF);
    std::fclose(outF);
    if (written != out.size()) {
        res.errorMessage = "Short write while saving ESP image BIN";
        return res;
    }

    res.valid = true;
    res.segmentCount = emittedSegs;
    res.entryPoint = eEntry;
    res.imageSizeBytes = static_cast<uint32_t>(out.size());
    res.flashBytes = flashBytes;
    res.ramBytes = ramBytes;
    return res;
}

} // namespace ardroid
