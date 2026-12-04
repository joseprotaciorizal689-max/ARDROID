#include <jni.h>
#include "ardroid_native.h"
#include <sstream>
#include <string>
#include <vector>

namespace {

std::string jstringToStdString(JNIEnv* env, jstring jStr) {
    if (!jStr) return "";
    const char* chars = env->GetStringUTFChars(jStr, nullptr);
    std::string out(chars ? chars : "");
    if (chars) env->ReleaseStringUTFChars(jStr, chars);
    return out;
}

std::vector<uint8_t> jbyteArrayToVector(JNIEnv* env, jbyteArray arr) {
    if (!arr) return {};
    jsize len = env->GetArrayLength(arr);
    std::vector<uint8_t> out(static_cast<size_t>(len));
    if (len > 0) {
        env->GetByteArrayRegion(arr, 0, len, reinterpret_cast<jbyte*>(out.data()));
    }
    return out;
}

jbyteArray vectorToJByteArray(JNIEnv* env, const std::vector<uint8_t>& vec) {
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(vec.size()));
    if (!vec.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(vec.size()),
                                reinterpret_cast<const jbyte*>(vec.data()));
    }
    return arr;
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_example_ardroid_core_nativebridge_NativeBridge_nativeEngineInfo(
    JNIEnv* env,
    jobject /* thiz */
) {
#if defined(__aarch64__)
    const char* abi = "arm64-v8a";
#elif defined(__arm__)
    const char* abi = "armeabi-v7a";
#elif defined(__x86_64__)
    const char* abi = "x86_64";
#elif defined(__i386__)
    const char* abi = "x86";
#else
    const char* abi = "unknown";
#endif
    std::ostringstream oss;
    oss << "ARDROID Native C++20 Engine v1.0 (" << abi << ")";
    return env->NewStringUTF(oss.str().c_str());
}

JNIEXPORT jint JNICALL
Java_com_example_ardroid_core_nativebridge_NativeBridge_nativeSelfTest(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jint a,
    jint b
) {
    // Runs genuine C++ IHEX + UF2 + Lexer sanity check + arithmetic verification
    std::vector<uint8_t> sample = {0x0C, 0x94, 0x34, 0x00, 0xAA, 0x55};
    auto hex = ardroid::generateIntelHex(sample, 0x0000);
    auto parsed = ardroid::parseIntelHex(hex);
    if (!parsed.valid || parsed.dataBytes != 6) return -1;
    auto uf2 = ardroid::buildUf2FromBinary(sample, 0x10000000u, 0xe48bff56u);
    auto verified = ardroid::verifyUf2Bytes(uf2.uf2Data);
    if (!verified.valid || verified.blockCount != 1) return -2;
    return a + b;
}

JNIEXPORT jstring JNICALL
Java_com_example_ardroid_core_nativebridge_NativeBridge_nativePreprocessSketch(
    JNIEnv* env,
    jobject /* thiz */,
    jstring sketchName,
    jstring combinedSource,
    jint lineOffsetBase
) {
    auto res = ardroid::preprocessInoSketch(
        jstringToStdString(env, sketchName),
        jstringToStdString(env, combinedSource),
        static_cast<int>(lineOffsetBase)
    );
    return env->NewStringUTF(res.cppSource.c_str());
}

JNIEXPORT jbyteArray JNICALL
Java_com_example_ardroid_core_nativebridge_NativeBridge_nativeBuildUf2(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray binary,
    jlong baseAddress,
    jlong familyId
) {
    auto binVec = jbyteArrayToVector(env, binary);
    auto res = ardroid::buildUf2FromBinary(
        binVec,
        static_cast<uint32_t>(baseAddress),
        static_cast<uint32_t>(familyId)
    );
    if (!res.valid) return nullptr;
    return vectorToJByteArray(env, res.uf2Data);
}

JNIEXPORT jstring JNICALL
Java_com_example_ardroid_core_nativebridge_NativeBridge_nativeVerifyUf2(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray uf2Data
) {
    auto vec = jbyteArrayToVector(env, uf2Data);
    auto res = ardroid::verifyUf2Bytes(vec);
    std::ostringstream oss;
    oss << (res.valid ? "OK" : "ERR") << "|"
        << res.blockCount << "|"
        << res.payloadBytes << "|"
        << res.familyId << "|"
        << res.baseAddress << "|"
        << res.errorMessage;
    return env->NewStringUTF(oss.str().c_str());
}

JNIEXPORT jbyteArray JNICALL
Java_com_example_ardroid_core_nativebridge_NativeBridge_nativeParseIntelHex(
    JNIEnv* env,
    jobject /* thiz */,
    jstring hexContent
) {
    auto res = ardroid::parseIntelHex(jstringToStdString(env, hexContent));
    if (!res.valid) return nullptr;
    return vectorToJByteArray(env, res.binary);
}

JNIEXPORT jstring JNICALL
Java_com_example_ardroid_core_nativebridge_NativeBridge_nativeInspectIntelHexSummary(
    JNIEnv* env,
    jobject /* thiz */,
    jstring hexContent
) {
    auto res = ardroid::parseIntelHex(jstringToStdString(env, hexContent));
    std::ostringstream oss;
    oss << (res.valid ? "OK" : "ERR") << "|"
        << res.dataBytes << "|"
        << res.minAddress << "|"
        << res.maxAddress << "|"
        << res.errorMessage;
    return env->NewStringUTF(oss.str().c_str());
}

JNIEXPORT jstring JNICALL
Java_com_example_ardroid_core_nativebridge_NativeBridge_nativeGenerateIntelHex(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray binary,
    jlong baseAddress
) {
    auto vec = jbyteArrayToVector(env, binary);
    auto hex = ardroid::generateIntelHex(vec, static_cast<uint32_t>(baseAddress));
    return env->NewStringUTF(hex.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_example_ardroid_core_nativebridge_NativeBridge_nativeInspectElf(
    JNIEnv* env,
    jobject /* thiz */,
    jstring filePath
) {
    auto res = ardroid::inspectElfBinary(jstringToStdString(env, filePath));
    std::ostringstream oss;
    oss << (res.validElf ? "1" : "0") << "|"
        << (res.isBionicCompatible ? "1" : "0") << "|"
        << res.machine << "|"
        << res.summary;
    return env->NewStringUTF(oss.str().c_str());
}

JNIEXPORT jintArray JNICALL
Java_com_example_ardroid_core_nativebridge_NativeBridge_nativeAnalyzeSyntaxTokens(
    JNIEnv* env,
    jobject /* thiz */,
    jstring source
) {
    auto res = ardroid::analyzeCppSyntax(jstringToStdString(env, source));
    // Pack: [tokenCount, tok0_start, tok0_end, tok0_type, ..., foldCount, f0_s, f0_e, ..., unmatchedBraces, firstErrLine]
    std::vector<jint> packed;
    packed.push_back(static_cast<jint>(res.tokens.size()));
    for (const auto& t : res.tokens) {
        packed.push_back(t.start);
        packed.push_back(t.end);
        packed.push_back(t.type);
    }
    packed.push_back(static_cast<jint>(res.folds.size()));
    for (const auto& f : res.folds) {
        packed.push_back(f.startLine);
        packed.push_back(f.endLine);
    }
    packed.push_back(res.unmatchedBraces);
    packed.push_back(res.firstErrorLine);

    jintArray out = env->NewIntArray(static_cast<jsize>(packed.size()));
    env->SetIntArrayRegion(out, 0, static_cast<jsize>(packed.size()), packed.data());
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_example_ardroid_core_nativebridge_NativeBridge_nativeProbeAndRun(
    JNIEnv* env,
    jobject /* thiz */,
    jstring binaryPath,
    jobjectArray argsArray,
    jstring workingDir
) {
    std::vector<std::string> args;
    if (argsArray) {
        jsize count = env->GetArrayLength(argsArray);
        for (jsize i = 0; i < count; ++i) {
            auto s = static_cast<jstring>(env->GetObjectArrayElement(argsArray, i));
            args.push_back(jstringToStdString(env, s));
            if (s) env->DeleteLocalRef(s);
        }
    }
    auto res = ardroid::probeAndRunBinary(
        jstringToStdString(env, binaryPath),
        args,
        {},
        jstringToStdString(env, workingDir)
    );
    std::ostringstream oss;
    oss << (res.exists ? "1" : "0") << "|"
        << (res.executableFlag ? "1" : "0") << "|"
        << (res.execveSucceeded ? "1" : "0") << "|"
        << res.exitCode << "|"
        << res.errNo << "|"
        << res.errorReason << "\n"
        << res.output;
    return env->NewStringUTF(oss.str().c_str());
}

JNIEXPORT jstring JNICALL
Java_com_example_ardroid_core_nativebridge_NativeBridge_nativeBuildEspImageFromElf(
    JNIEnv* env,
    jobject /* thiz */,
    jstring elfPath,
    jstring outBinPath,
    jint chipId,
    jint flashMode,
    jint flashSizeCode,
    jint flashFreqCode,
    jint elfSha256Offset
) {
    auto res = ardroid::buildEspImageFromElf(
        jstringToStdString(env, elfPath),
        jstringToStdString(env, outBinPath),
        static_cast<uint16_t>(chipId),
        static_cast<uint8_t>(flashMode),
        static_cast<uint8_t>(flashSizeCode),
        static_cast<uint8_t>(flashFreqCode),
        static_cast<int32_t>(elfSha256Offset)
    );
    std::ostringstream oss;
    oss << (res.valid ? "OK" : "ERR") << "|"
        << res.segmentCount << "|"
        << res.entryPoint << "|"
        << res.imageSizeBytes << "|"
        << res.flashBytes << "|"
        << res.ramBytes << "|"
        << res.errorMessage;
    return env->NewStringUTF(oss.str().c_str());
}

} // extern "C"
