#ifndef ARDROID_NATIVE_H
#define ARDROID_NATIVE_H

#include <cstdint>
#include <string>
#include <vector>

namespace ardroid {

struct PreprocessResult {
    bool success = false;
    std::string cppSource;
    std::vector<std::string> detectedIncludes;
    std::vector<std::string> extractedPrototypes;
    std::vector<std::string> diagnostics;
};

PreprocessResult preprocessInoSketch(
    const std::string& sketchName,
    const std::string& combinedSource,
    int lineOffsetBase
);

struct HexParseResult {
    bool valid = false;
    uint32_t dataBytes = 0;
    uint32_t minAddress = 0;
    uint32_t maxAddress = 0;
    std::string errorMessage;
    std::vector<uint8_t> binary;
};

HexParseResult parseIntelHex(const std::string& hexContent);
std::string generateIntelHex(const std::vector<uint8_t>& binary, uint32_t baseAddress);

struct Uf2BuildResult {
    bool valid = false;
    uint32_t blockCount = 0;
    uint32_t payloadBytes = 0;
    std::string errorMessage;
    std::vector<uint8_t> uf2Data;
};

Uf2BuildResult buildUf2FromBinary(
    const std::vector<uint8_t>& binary,
    uint32_t baseAddress,
    uint32_t familyId
);

struct Uf2VerifyResult {
    bool valid = false;
    uint32_t blockCount = 0;
    uint32_t familyId = 0;
    uint32_t baseAddress = 0;
    uint32_t payloadBytes = 0;
    std::string errorMessage;
};

Uf2VerifyResult verifyUf2Bytes(const std::vector<uint8_t>& uf2Data);

struct EspImageInfo {
    bool valid = false;
    uint8_t magic = 0;
    uint8_t segmentCount = 0;
    uint8_t flashMode = 0;
    uint8_t flashSize = 0;
    uint8_t flashFreq = 0;
    uint32_t entryPoint = 0;
    std::string errorMessage;
};

EspImageInfo inspectEspImage(const std::vector<uint8_t>& image);

struct EspImageBuildResult {
    bool valid = false;
    uint32_t segmentCount = 0;
    uint32_t entryPoint = 0;
    uint32_t imageSizeBytes = 0;
    uint32_t flashBytes = 0;
    uint32_t ramBytes = 0;
    std::string errorMessage;
};

EspImageBuildResult buildEspImageFromElf(
    const std::string& elfFilePath,
    const std::string& outBinPath,
    uint16_t chipId,
    uint8_t flashMode,
    uint8_t flashSizeCode,
    uint8_t flashFreqCode,
    int32_t elfSha256Offset = 0xb0
);

struct ElfInspectionResult {
    bool validElf = false;
    uint16_t elfClass = 0; // 1 = 32-bit, 2 = 64-bit
    uint16_t machine = 0;  // 0xB7 = AArch64, 0x3E = x86_64, 0x28 = ARM, 0xF3 = RISC-V
    std::string interpreter;
    bool isBionicCompatible = false;
    std::string summary;
};

ElfInspectionResult inspectElfBinary(const std::string& filePath);

struct SyntaxToken {
    int32_t start;
    int32_t end;
    int32_t type; // 0=keyword, 1=type, 2=preprocessor, 3=string, 4=comment, 5=number, 6=function
};

struct FoldRange {
    int32_t startLine;
    int32_t endLine;
};

struct LexAnalysisResult {
    std::vector<SyntaxToken> tokens;
    std::vector<FoldRange> folds;
    int32_t unmatchedBraces = 0;
    int32_t firstErrorLine = -1;
    std::string diagnostic;
};

LexAnalysisResult analyzeCppSyntax(const std::string& source);

struct ExecProbeResult {
    bool exists = false;
    bool readable = false;
    bool executableFlag = false;
    bool execveSucceeded = false;
    int32_t exitCode = -1;
    int32_t errNo = 0;
    std::string output;
    std::string errorReason;
};

ExecProbeResult probeAndRunBinary(
    const std::string& binaryPath,
    const std::vector<std::string>& args,
    const std::vector<std::string>& envVars,
    const std::string& workingDir
);

} // namespace ardroid

#endif // ARDROID_NATIVE_H
