package com.example.ardroid.editor

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import com.example.ardroid.core.nativebridge.CodeFoldRange
import com.example.ardroid.core.nativebridge.NativeBridge
import com.example.ardroid.core.nativebridge.SyntaxToken
import com.example.ui.theme.SyntaxColorsDark
import com.example.ui.theme.SyntaxColorsLight

data class EditorTab(
    val relativePath: String,
    val fileName: String,
    val content: String,
    val isDirty: Boolean = false,
    val cursorOffset: Int = 0,
    val undoStack: List<String> = emptyList(),
    val redoStack: List<String> = emptyList(),
    val collapsedFoldStartLines: Set<Int> = emptySet(),
)

data class SearchMatch(
    val start: Int,
    val end: Int,
    val line: Int,
)

object CodeEditorEngine {

    val supportedExtensions = setOf(
        "ino", "c", "cpp", "h", "hpp", "cxx", "s", "json", "txt", "cmake", "defaults",
    )

    private val embeddedCompletions = listOf(
        "setup()", "loop()", "Serial.begin(115200);", "Serial.println();", "Serial.printf();",
        "pinMode(pin, OUTPUT);", "digitalWrite(pin, HIGH);", "digitalRead(pin)",
        "analogRead(pin)", "analogWrite(pin, val)", "delay(100);", "millis()", "micros()",
        "#include <Arduino.h>", "#include <Wire.h>", "#include <SPI.h>", "#include <WiFi.h>",
        "uint8_t", "uint16_t", "uint32_t", "int32_t", "constexpr", "volatile",
        "gpio_init(", "gpio_set_dir(", "gpio_put(", "sleep_ms(", "stdio_init_all();",
        "vTaskDelay(pdMS_TO_TICKS(100));", "esp_chip_info(", "ESP.getFreeHeap()",
    )

    fun highlightCode(source: String, darkTheme: Boolean): Pair<AnnotatedString, List<CodeFoldRange>> {
        val analysis = if (NativeBridge.isLoaded) {
            NativeBridge.analyzeSyntax(source)
        } else {
            fallbackKotlinAnalyze(source)
        }

        val palette = if (darkTheme) {
            mapOf(
                SyntaxToken.TokenType.KEYWORD to SyntaxColorsDark.Keyword,
                SyntaxToken.TokenType.TYPE to SyntaxColorsDark.Type,
                SyntaxToken.TokenType.PREPROCESSOR to SyntaxColorsDark.Preprocessor,
                SyntaxToken.TokenType.STRING to SyntaxColorsDark.StringLiteral,
                SyntaxToken.TokenType.COMMENT to SyntaxColorsDark.Comment,
                SyntaxToken.TokenType.NUMBER to SyntaxColorsDark.Number,
                SyntaxToken.TokenType.FUNCTION to SyntaxColorsDark.Function,
            )
        } else {
            mapOf(
                SyntaxToken.TokenType.KEYWORD to SyntaxColorsLight.Keyword,
                SyntaxToken.TokenType.TYPE to SyntaxColorsLight.Type,
                SyntaxToken.TokenType.PREPROCESSOR to SyntaxColorsLight.Preprocessor,
                SyntaxToken.TokenType.STRING to SyntaxColorsLight.StringLiteral,
                SyntaxToken.TokenType.COMMENT to SyntaxColorsLight.Comment,
                SyntaxToken.TokenType.NUMBER to SyntaxColorsLight.Number,
                SyntaxToken.TokenType.FUNCTION to SyntaxColorsLight.Function,
            )
        }

        val annotated = buildAnnotatedString {
            append(source)
            for (tok in analysis.tokens) {
                if (tok.start in 0 until tok.end && tok.end <= source.length) {
                    val color: Color = palette[tok.type] ?: continue
                    val weight = if (tok.type == SyntaxToken.TokenType.KEYWORD) FontWeight.SemiBold else FontWeight.Normal
                    addStyle(SpanStyle(color = color, fontWeight = weight), tok.start, tok.end)
                }
            }
        }
        return annotated to analysis.folds
    }

    fun findMatchingBracketIndex(source: String, cursorOffset: Int): Int? {
        if (source.isEmpty()) return null
        val checkIdx = when {
            cursorOffset in source.indices && source[cursorOffset] in "{}()[]" -> cursorOffset
            cursorOffset - 1 in source.indices && source[cursorOffset - 1] in "{}()[]" -> cursorOffset - 1
            else -> return null
        }
        val ch = source[checkIdx]
        val (matchChar, dir) = when (ch) {
            '{' -> '}' to 1
            '(' -> ')' to 1
            '[' -> ']' to 1
            '}' -> '{' to -1
            ')' -> '(' to -1
            ']' -> '[' to -1
            else -> return null
        }
        var depth = 0
        var i = checkIdx
        while (i in source.indices) {
            if (source[i] == ch) depth++
            else if (source[i] == matchChar) {
                depth--
                if (depth == 0) return i
            }
            i += dir
        }
        return null
    }

    fun applyAutoIndentOnNewline(previousText: String, newText: String, cursorPos: Int, tabSize: Int): Pair<String, Int>? {
        if (newText.length != previousText.length + 1) return null
        val insertedAt = (cursorPos - 1).coerceIn(0, newText.lastIndex)
        if (insertedAt !in newText.indices || newText[insertedAt] != '\n') return null

        val lineStart = newText.lastIndexOf('\n', insertedAt - 1).let { if (it < 0) 0 else it + 1 }
        val prevLine = newText.substring(lineStart, insertedAt)
        val leadingSpaces = prevLine.takeWhile { it == ' ' || it == '\t' }
        val extra = if (prevLine.trimEnd().endsWith("{")) " ".repeat(tabSize) else ""
        val indent = leadingSpaces + extra
        if (indent.isEmpty()) return null

        val updated = newText.substring(0, insertedAt + 1) + indent + newText.substring(insertedAt + 1)
        return updated to (insertedAt + 1 + indent.length)
    }

    fun suggestCompletions(source: String, cursorOffset: Int): List<String> {
        val safeCursor = cursorOffset.coerceIn(0, source.length)
        var start = safeCursor
        while (start > 0 && (source[start - 1].isLetterOrDigit() || source[start - 1] in "_.#")) {
            start--
        }
        val prefix = source.substring(start, safeCursor)
        if (prefix.length < 2) return emptyList()
        return embeddedCompletions.filter {
            it.startsWith(prefix, ignoreCase = true) && it != prefix
        }.take(6)
    }

    fun findMatches(source: String, query: String, ignoreCase: Boolean = true): List<SearchMatch> {
        if (query.isEmpty()) return emptyList()
        val matches = mutableListOf<SearchMatch>()
        var idx = source.indexOf(query, 0, ignoreCase)
        while (idx >= 0) {
            val line = source.substring(0, idx).count { it == '\n' } + 1
            matches.add(SearchMatch(idx, idx + query.length, line))
            idx = source.indexOf(query, idx + query.length.coerceAtLeast(1), ignoreCase)
        }
        return matches
    }

    private fun fallbackKotlinAnalyze(source: String): com.example.ardroid.core.nativebridge.SyntaxAnalysis {
        val tokens = mutableListOf<SyntaxToken>()
        val regex = Regex("""(#\w+[^\n]*)|(//[^\n]*)|("(?:\\.|[^"\\])*")|\b(void|int|uint8_t|uint16_t|uint32_t|bool|char|float|double|const|return|if|else|for|while|setup|loop|String)\b|\b(\d+)\b""")
        for (m in regex.findAll(source)) {
            val type = when {
                m.groups[1] != null -> SyntaxToken.TokenType.PREPROCESSOR
                m.groups[2] != null -> SyntaxToken.TokenType.COMMENT
                m.groups[3] != null -> SyntaxToken.TokenType.STRING
                m.groups[4] != null -> SyntaxToken.TokenType.KEYWORD
                else -> SyntaxToken.TokenType.NUMBER
            }
            tokens.add(SyntaxToken(m.range.first, m.range.last + 1, type))
        }
        return com.example.ardroid.core.nativebridge.SyntaxAnalysis(tokens, emptyList(), 0, -1)
    }
}
