#include "ardroid_native.h"
#include <cctype>
#include <sstream>
#include <unordered_set>

namespace ardroid {

namespace {

bool isIdentifierChar(char c) {
    return std::isalnum(static_cast<unsigned char>(c)) || c == '_';
}

std::string trim(const std::string& s) {
    size_t start = 0;
    while (start < s.size() && std::isspace(static_cast<unsigned char>(s[start]))) start++;
    size_t end = s.size();
    while (end > start && std::isspace(static_cast<unsigned char>(s[end - 1]))) end--;
    return s.substr(start, end - start);
}

std::string stripCommentsAndStrings(const std::string& src) {
    std::string out;
    out.reserve(src.size());
    enum class State { Normal, LineComment, BlockComment, StringLit, CharLit };
    State st = State::Normal;
    for (size_t i = 0; i < src.size(); ++i) {
        char c = src[i];
        char next = (i + 1 < src.size()) ? src[i + 1] : '\0';
        switch (st) {
            case State::Normal:
                if (c == '/' && next == '/') {
                    st = State::LineComment;
                    out.push_back(' ');
                    out.push_back(' ');
                    ++i;
                } else if (c == '/' && next == '*') {
                    st = State::BlockComment;
                    out.push_back(' ');
                    out.push_back(' ');
                    ++i;
                } else if (c == '"') {
                    st = State::StringLit;
                    out.push_back('"');
                } else if (c == '\'') {
                    st = State::CharLit;
                    out.push_back('\'');
                } else {
                    out.push_back(c);
                }
                break;
            case State::LineComment:
                if (c == '\n') {
                    st = State::Normal;
                    out.push_back('\n');
                } else {
                    out.push_back(' ');
                }
                break;
            case State::BlockComment:
                if (c == '*' && next == '/') {
                    st = State::Normal;
                    out.push_back(' ');
                    out.push_back(' ');
                    ++i;
                } else {
                    out.push_back(c == '\n' ? '\n' : ' ');
                }
                break;
            case State::StringLit:
                if (c == '\\' && i + 1 < src.size()) {
                    out.push_back(' ');
                    out.push_back(' ');
                    ++i;
                } else if (c == '"') {
                    st = State::Normal;
                    out.push_back('"');
                } else {
                    out.push_back(c == '\n' ? '\n' : ' ');
                }
                break;
            case State::CharLit:
                if (c == '\\' && i + 1 < src.size()) {
                    out.push_back(' ');
                    out.push_back(' ');
                    ++i;
                } else if (c == '\'') {
                    st = State::Normal;
                    out.push_back('\'');
                } else {
                    out.push_back(' ');
                }
                break;
        }
    }
    return out;
}

} // namespace

PreprocessResult preprocessInoSketch(
    const std::string& sketchName,
    const std::string& combinedSource,
    int lineOffsetBase
) {
    PreprocessResult result;
    std::string cleaned = stripCommentsAndStrings(combinedSource);

    // 1. Detect #include directives and first non-preprocessor line
    std::istringstream iss(combinedSource);
    std::string line;
    int lineNum = 0;
    int insertPrototypeAfterLine = 0;
    bool hasArduinoInclude = false;

    while (std::getline(iss, line)) {
        lineNum++;
        std::string t = trim(line);
        if (t.rfind("#include", 0) == 0) {
            insertPrototypeAfterLine = lineNum;
            auto lt = t.find('<');
            auto gt = t.find('>');
            if (lt != std::string::npos && gt != std::string::npos && gt > lt + 1) {
                std::string inc = t.substr(lt + 1, gt - lt - 1);
                result.detectedIncludes.push_back(inc);
                if (inc == "Arduino.h") hasArduinoInclude = true;
            } else {
                auto q1 = t.find('"');
                auto q2 = t.find('"', q1 == std::string::npos ? 0 : q1 + 1);
                if (q1 != std::string::npos && q2 != std::string::npos && q2 > q1 + 1) {
                    std::string inc = t.substr(q1 + 1, q2 - q1 - 1);
                    result.detectedIncludes.push_back(inc);
                    if (inc == "Arduino.h") hasArduinoInclude = true;
                }
            }
        }
    }

    // 2. Scan top-level (braceDepth == 0) function definitions to auto-generate prototypes
    static const std::unordered_set<std::string> controlKeywords = {
        "if", "else", "for", "while", "switch", "catch", "return", "sizeof", "alignof", "decltype"
    };
    int braceDepth = 0;
    int parenDepth = 0;
    size_t statementStart = 0;
    for (size_t i = 0; i < cleaned.size(); ++i) {
        char c = cleaned[i];
        if (c == '(') {
            parenDepth++;
        } else if (c == ')') {
            if (parenDepth > 0) parenDepth--;
        } else if (c == '{') {
            if (braceDepth == 0 && parenDepth == 0) {
                std::string header = trim(cleaned.substr(statementStart, i - statementStart));
                // Check if header looks like a function definition: contains '(' and ')' and not class/struct/enum/namespace
                auto openParen = header.find('(');
                auto closeParen = header.rfind(')');
                if (openParen != std::string::npos && closeParen != std::string::npos && closeParen > openParen) {
                    std::string beforeParen = trim(header.substr(0, openParen));
                    if (beforeParen.find("class ") == std::string::npos &&
                        beforeParen.find("struct ") == std::string::npos &&
                        beforeParen.find("namespace ") == std::string::npos &&
                        beforeParen.find("enum ") == std::string::npos &&
                        beforeParen.find('=') == std::string::npos &&
                        beforeParen.find('#') == std::string::npos) {
                        // Find last token before '('
                        size_t endName = beforeParen.size();
                        while (endName > 0 && std::isspace(static_cast<unsigned char>(beforeParen[endName - 1]))) endName--;
                        size_t startName = endName;
                        while (startName > 0 && isIdentifierChar(beforeParen[startName - 1])) startName--;
                        std::string funcName = beforeParen.substr(startName, endName - startName);
                        if (!funcName.empty() && controlKeywords.find(funcName) == controlKeywords.end()) {
                            // Normalize whitespace
                            std::string proto;
                            bool lastSpace = false;
                            for (char hc : header) {
                                if (std::isspace(static_cast<unsigned char>(hc))) {
                                    if (!lastSpace) {
                                        proto.push_back(' ');
                                        lastSpace = true;
                                    }
                                } else {
                                    proto.push_back(hc);
                                    lastSpace = false;
                                }
                            }
                            proto += ";";
                            result.extractedPrototypes.push_back(proto);
                        }
                    }
                }
            }
            braceDepth++;
        } else if (c == '}') {
            if (braceDepth > 0) braceDepth--;
            if (braceDepth == 0) {
                statementStart = i + 1;
            }
        } else if (c == ';' && braceDepth == 0 && parenDepth == 0) {
            statementStart = i + 1;
        }
    }

    // 3. Emit preprocessed C++ translation unit with #line directives
    std::ostringstream out;
    if (!hasArduinoInclude) {
        out << "#include <Arduino.h>\n";
    }

    std::istringstream srcLines(combinedSource);
    int cur = 0;
    bool injectedProtos = false;
    while (std::getline(srcLines, line)) {
        cur++;
        if (cur == 1) {
            out << "#line " << (lineOffsetBase + 1) << " \"" << sketchName << ".ino\"\n";
        }
        out << line << "\n";
        if (!injectedProtos && cur >= insertPrototypeAfterLine) {
            if (!result.extractedPrototypes.empty()) {
                out << "// Auto-generated prototypes by ARDROID native preprocessor\n";
                for (const auto& p : result.extractedPrototypes) {
                    out << p << "\n";
                }
                out << "#line " << (lineOffsetBase + cur + 1) << " \"" << sketchName << ".ino\"\n";
            }
            injectedProtos = true;
        }
    }

    result.cppSource = out.str();
    result.success = true;
    return result;
}

} // namespace ardroid
