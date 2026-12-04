#include "ardroid_native.h"
#include <cctype>
#include <unordered_set>
#include <vector>

namespace ardroid {

LexAnalysisResult analyzeCppSyntax(const std::string& source) {
    static const std::unordered_set<std::string> keywords = {
        "alignas", "alignof", "and", "asm", "auto", "break", "case", "catch", "class",
        "const", "constexpr", "consteval", "continue", "default", "delete", "do", "else",
        "enum", "explicit", "extern", "false", "for", "friend", "goto", "if", "inline",
        "mutable", "namespace", "new", "noexcept", "nullptr", "operator", "private",
        "protected", "public", "return", "sizeof", "static", "static_assert", "struct",
        "switch", "template", "this", "throw", "true", "try", "typedef", "typename",
        "union", "using", "virtual", "volatile", "while"
    };

    static const std::unordered_set<std::string> types = {
        "void", "bool", "char", "short", "int", "long", "float", "double", "signed",
        "unsigned", "uint8_t", "uint16_t", "uint32_t", "uint64_t", "int8_t", "int16_t",
        "int32_t", "int64_t", "size_t", "String", "boolean", "byte", "word",
        "gpio_num_t", "esp_err_t", "uint", "absolute_time_t"
    };

    LexAnalysisResult res;
    std::vector<int32_t> braceLineStack;
    int32_t currentLine = 0;
    size_t i = 0;
    size_t n = source.size();

    while (i < n) {
        char c = source[i];
        if (c == '\n') {
            currentLine++;
            i++;
            continue;
        }
        if (std::isspace(static_cast<unsigned char>(c))) {
            i++;
            continue;
        }
        // Preprocessor line
        if (c == '#') {
            size_t start = i;
            while (i < n && source[i] != '\n') {
                if (source[i] == '\\' && i + 1 < n && source[i + 1] == '\n') {
                    currentLine++;
                    i += 2;
                } else {
                    i++;
                }
            }
            res.tokens.push_back({static_cast<int32_t>(start), static_cast<int32_t>(i), 2});
            continue;
        }
        // Line comment
        if (c == '/' && i + 1 < n && source[i + 1] == '/') {
            size_t start = i;
            while (i < n && source[i] != '\n') i++;
            res.tokens.push_back({static_cast<int32_t>(start), static_cast<int32_t>(i), 4});
            continue;
        }
        // Block comment
        if (c == '/' && i + 1 < n && source[i + 1] == '*') {
            size_t start = i;
            i += 2;
            while (i < n) {
                if (source[i] == '\n') currentLine++;
                if (source[i] == '*' && i + 1 < n && source[i + 1] == '/') {
                    i += 2;
                    break;
                }
                i++;
            }
            res.tokens.push_back({static_cast<int32_t>(start), static_cast<int32_t>(i), 4});
            continue;
        }
        // String or char literal
        if (c == '"' || c == '\'') {
            char quote = c;
            size_t start = i++;
            while (i < n) {
                if (source[i] == '\\' && i + 1 < n) {
                    i += 2;
                    continue;
                }
                if (source[i] == '\n') currentLine++;
                if (source[i] == quote) {
                    i++;
                    break;
                }
                i++;
            }
            res.tokens.push_back({static_cast<int32_t>(start), static_cast<int32_t>(i), 3});
            continue;
        }
        // Number
        if (std::isdigit(static_cast<unsigned char>(c))) {
            size_t start = i;
            while (i < n && (std::isalnum(static_cast<unsigned char>(source[i])) || source[i] == '.' || source[i] == '_')) {
                i++;
            }
            res.tokens.push_back({static_cast<int32_t>(start), static_cast<int32_t>(i), 5});
            continue;
        }
        // Identifier
        if (std::isalpha(static_cast<unsigned char>(c)) || c == '_') {
            size_t start = i;
            while (i < n && (std::isalnum(static_cast<unsigned char>(source[i])) || source[i] == '_')) {
                i++;
            }
            std::string word = source.substr(start, i - start);
            if (keywords.find(word) != keywords.end()) {
                res.tokens.push_back({static_cast<int32_t>(start), static_cast<int32_t>(i), 0});
            } else if (types.find(word) != types.end()) {
                res.tokens.push_back({static_cast<int32_t>(start), static_cast<int32_t>(i), 1});
            } else {
                size_t j = i;
                while (j < n && source[j] == ' ') j++;
                if (j < n && source[j] == '(') {
                    res.tokens.push_back({static_cast<int32_t>(start), static_cast<int32_t>(i), 6});
                }
            }
            continue;
        }
        // Braces for folding & basic diagnostic
        if (c == '{') {
            braceLineStack.push_back(currentLine);
        } else if (c == '}') {
            if (braceLineStack.empty()) {
                res.unmatchedBraces++;
                if (res.firstErrorLine < 0) res.firstErrorLine = currentLine;
                res.diagnostic = "Unmatched closing brace '}' on line " + std::to_string(currentLine + 1);
            } else {
                int32_t openLine = braceLineStack.back();
                braceLineStack.pop_back();
                if (currentLine > openLine) {
                    res.folds.push_back({openLine, currentLine});
                }
            }
        }
        i++;
    }

    if (!braceLineStack.empty()) {
        res.unmatchedBraces += static_cast<int32_t>(braceLineStack.size());
        if (res.firstErrorLine < 0) {
            res.firstErrorLine = braceLineStack.back();
            res.diagnostic = "Unclosed opening brace '{' on line " + std::to_string(braceLineStack.back() + 1);
        }
    }
    return res;
}

} // namespace ardroid
