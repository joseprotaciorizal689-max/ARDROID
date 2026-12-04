package com.example.ardroid.core.nativebridge

data class SyntaxToken(
    val start: Int,
    val end: Int,
    val type: TokenType,
) {
    enum class TokenType {
        KEYWORD,
        TYPE,
        PREPROCESSOR,
        STRING,
        COMMENT,
        NUMBER,
        FUNCTION,
    }
}

data class CodeFoldRange(
    val startLine: Int,
    val endLine: Int,
)

data class SyntaxAnalysis(
    val tokens: List<SyntaxToken>,
    val folds: List<CodeFoldRange>,
    val unmatchedBraces: Int,
    val firstErrorLine: Int,
)

data class Uf2Verification(
    val valid: Boolean,
    val blockCount: Int,
    val payloadBytes: Int,
    val familyId: Long,
    val baseAddress: Long,
    val errorMessage: String,
)

data class HexInspection(
    val valid: Boolean,
    val dataBytes: Int,
    val minAddress: Long,
    val maxAddress: Long,
    val errorMessage: String,
)

data class ElfInspection(
    val validElf: Boolean,
    val isBionicCompatible: Boolean,
    val machineCode: Int,
    val summary: String,
)

data class NativeExecResult(
    val exists: Boolean,
    val executableFlag: Boolean,
    val execveSucceeded: Boolean,
    val exitCode: Int,
    val errNo: Int,
    val errorReason: String,
    val output: String,
)

data class EspImageBuildResult(
    val valid: Boolean,
    val segmentCount: Int,
    val entryPoint: Long,
    val imageSizeBytes: Long,
    val flashBytes: Long,
    val ramBytes: Long,
    val errorMessage: String,
)

object NativeBridge {
    val isLoaded: Boolean
    val loadError: String?

    init {
        var loaded = false
        var err: String? = null
        try {
            System.loadLibrary("ardroid_native")
            loaded = true
        } catch (t: UnsatisfiedLinkError) {
            err = t.message
        } catch (t: Throwable) {
            err = t.message
        }
        isLoaded = loaded
        loadError = err
    }

    private external fun nativeEngineInfo(): String
    private external fun nativeSelfTest(a: Int, b: Int): Int
    private external fun nativePreprocessSketch(
        sketchName: String,
        combinedSource: String,
        lineOffsetBase: Int,
    ): String

    private external fun nativeBuildUf2(
        binary: ByteArray,
        baseAddress: Long,
        familyId: Long,
    ): ByteArray?

    private external fun nativeVerifyUf2(uf2Data: ByteArray): String
    private external fun nativeParseIntelHex(hexContent: String): ByteArray?
    private external fun nativeInspectIntelHexSummary(hexContent: String): String
    private external fun nativeGenerateIntelHex(binary: ByteArray, baseAddress: Long): String
    private external fun nativeInspectElf(filePath: String): String
    private external fun nativeAnalyzeSyntaxTokens(source: String): IntArray
    private external fun nativeProbeAndRun(
        binaryPath: String,
        argsArray: Array<String>,
        workingDir: String,
    ): String

    private external fun nativeBuildEspImageFromElf(
        elfPath: String,
        outBinPath: String,
        chipId: Int,
        flashMode: Int,
        flashSizeCode: Int,
        flashFreqCode: Int,
        elfSha256Offset: Int,
    ): String

    fun engineInfo(): String =
        if (isLoaded) nativeEngineInfo()
        else "JVM/Robolectric mode (native library not loaded: ${loadError ?: "unknown"})"

    fun runSelfTest(a: Int = 19, b: Int = 23): Int =
        if (isLoaded) nativeSelfTest(a, b) else -999

    fun preprocessSketch(sketchName: String, combinedSource: String, lineOffsetBase: Int = 0): String {
        if (isLoaded) {
            return nativePreprocessSketch(sketchName, combinedSource, lineOffsetBase)
        }
        return if (combinedSource.contains("<Arduino.h>")) combinedSource
        else "#include <Arduino.h>\n#line 1 \"$sketchName.ino\"\n$combinedSource"
    }

    fun buildUf2(binary: ByteArray, baseAddress: Long = 0x10000000L, familyId: Long = 0xe48bff56L): ByteArray? =
        if (isLoaded) nativeBuildUf2(binary, baseAddress, familyId) else null

    fun verifyUf2(uf2Data: ByteArray): Uf2Verification {
        if (!isLoaded) {
            return Uf2Verification(false, 0, 0, 0, 0, "Native library not loaded")
        }
        val parts = nativeVerifyUf2(uf2Data).split("|", limit = 6)
        return Uf2Verification(
            valid = parts.getOrNull(0) == "OK",
            blockCount = parts.getOrNull(1)?.toIntOrNull() ?: 0,
            payloadBytes = parts.getOrNull(2)?.toIntOrNull() ?: 0,
            familyId = parts.getOrNull(3)?.toLongOrNull() ?: 0L,
            baseAddress = parts.getOrNull(4)?.toLongOrNull() ?: 0L,
            errorMessage = parts.getOrNull(5).orEmpty(),
        )
    }

    fun parseIntelHex(hexContent: String): ByteArray? =
        if (isLoaded) nativeParseIntelHex(hexContent) else null

    fun inspectIntelHex(hexContent: String): HexInspection {
        if (!isLoaded) {
            return HexInspection(false, 0, 0, 0, "Native library not loaded")
        }
        val parts = nativeInspectIntelHexSummary(hexContent).split("|", limit = 5)
        return HexInspection(
            valid = parts.getOrNull(0) == "OK",
            dataBytes = parts.getOrNull(1)?.toIntOrNull() ?: 0,
            minAddress = parts.getOrNull(2)?.toLongOrNull() ?: 0L,
            maxAddress = parts.getOrNull(3)?.toLongOrNull() ?: 0L,
            errorMessage = parts.getOrNull(4).orEmpty(),
        )
    }

    fun generateIntelHex(binary: ByteArray, baseAddress: Long = 0L): String =
        if (isLoaded) nativeGenerateIntelHex(binary, baseAddress) else ""

    fun inspectElf(filePath: String): ElfInspection {
        if (!isLoaded) {
            return ElfInspection(false, false, 0, "Native library not loaded")
        }
        val parts = nativeInspectElf(filePath).split("|", limit = 4)
        return ElfInspection(
            validElf = parts.getOrNull(0) == "1",
            isBionicCompatible = parts.getOrNull(1) == "1",
            machineCode = parts.getOrNull(2)?.toIntOrNull() ?: 0,
            summary = parts.getOrNull(3).orEmpty(),
        )
    }

    fun analyzeSyntax(source: String): SyntaxAnalysis {
        if (!isLoaded) {
            return SyntaxAnalysis(emptyList(), emptyList(), 0, -1)
        }
        val arr = nativeAnalyzeSyntaxTokens(source)
        if (arr.isEmpty()) return SyntaxAnalysis(emptyList(), emptyList(), 0, -1)
        var idx = 0
        val tokenCount = arr[idx++]
        val types = SyntaxToken.TokenType.entries
        val tokens = ArrayList<SyntaxToken>(tokenCount)
        repeat(tokenCount) {
            if (idx + 2 < arr.size) {
                val s = arr[idx++]
                val e = arr[idx++]
                val t = arr[idx++].coerceIn(0, types.lastIndex)
                tokens.add(SyntaxToken(s, e, types[t]))
            }
        }
        val foldCount = if (idx < arr.size) arr[idx++] else 0
        val folds = ArrayList<CodeFoldRange>(foldCount)
        repeat(foldCount) {
            if (idx + 1 < arr.size) {
                val s = arr[idx++]
                val e = arr[idx++]
                folds.add(CodeFoldRange(s, e))
            }
        }
        val unmatched = if (idx < arr.size) arr[idx++] else 0
        val firstErr = if (idx < arr.size) arr[idx] else -1
        return SyntaxAnalysis(tokens, folds, unmatched, firstErr)
    }

    fun probeAndRun(binaryPath: String, args: List<String>, workingDir: String): NativeExecResult {
        if (!isLoaded) {
            return NativeExecResult(
                exists = false,
                executableFlag = false,
                execveSucceeded = false,
                exitCode = -1,
                errNo = -1,
                errorReason = "Native library not loaded in JVM test environment",
                output = "",
            )
        }
        val raw = nativeProbeAndRun(binaryPath, args.toTypedArray(), workingDir)
        val nl = raw.indexOf('\n')
        val header = if (nl >= 0) raw.substring(0, nl) else raw
        val body = if (nl >= 0) raw.substring(nl + 1) else ""
        val parts = header.split("|", limit = 6)
        return NativeExecResult(
            exists = parts.getOrNull(0) == "1",
            executableFlag = parts.getOrNull(1) == "1",
            execveSucceeded = parts.getOrNull(2) == "1",
            exitCode = parts.getOrNull(3)?.toIntOrNull() ?: -1,
            errNo = parts.getOrNull(4)?.toIntOrNull() ?: 0,
            errorReason = parts.getOrNull(5).orEmpty(),
            output = body,
        )
    }

    fun buildEspImageFromElf(
        elfPath: String,
        outBinPath: String,
        chipId: Int = 0x0009,
        flashMode: Int = 2, // DIO
        flashSizeCode: Int = 2, // 4MB
        flashFreqCode: Int = 0xF, // 80m
        elfSha256Offset: Int = 0xb0,
    ): EspImageBuildResult {
        if (!isLoaded) {
            return EspImageBuildResult(false, 0, 0, 0, 0, 0, "Native library not loaded")
        }
        val parts = nativeBuildEspImageFromElf(
            elfPath, outBinPath, chipId, flashMode, flashSizeCode, flashFreqCode, elfSha256Offset
        ).split("|", limit = 7)
        return EspImageBuildResult(
            valid = parts.getOrNull(0) == "OK",
            segmentCount = parts.getOrNull(1)?.toIntOrNull() ?: 0,
            entryPoint = parts.getOrNull(2)?.toLongOrNull() ?: 0L,
            imageSizeBytes = parts.getOrNull(3)?.toLongOrNull() ?: 0L,
            flashBytes = parts.getOrNull(4)?.toLongOrNull() ?: 0L,
            ramBytes = parts.getOrNull(5)?.toLongOrNull() ?: 0L,
            errorMessage = parts.getOrNull(6).orEmpty(),
        )
    }
}
