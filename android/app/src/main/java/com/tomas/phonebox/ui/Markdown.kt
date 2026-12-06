package com.tomas.phonebox.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp

/**
 * Markdown chico para mostrar respuestas de Claude (y chats) sin los asteriscos: **negrita**,
 * *cursiva* / _cursiva_, `código`, ~~tachado~~, [link](url) (queda el texto), títulos `#`, listas
 * `-`/`*`/`1.`, citas `>` y bloques ``` (en monoespaciada). No es CommonMark completo: lo que no
 * entiende queda tal cual.
 */
internal fun markdown(src: String, accent: Color, codeBg: Color): AnnotatedString = buildAnnotatedString {
    val code = SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg, fontSize = 13.sp)
    var inBlock = false
    val lines = src.replace("\r\n", "\n").split('\n')
    lines.forEachIndexed { n, raw ->
        val line = raw.trimEnd()
        if (line.trimStart().startsWith("```")) {
            inBlock = !inBlock
            return@forEachIndexed // la línea ``` no se muestra
        }
        if (inBlock) {
            withStyle(code) { append(raw) }
        } else {
            val t = line.trimStart()
            val indent = (line.length - t.length) / 2
            val heading = Regex("^(#{1,6})\\s+(.*)").find(t)
            val bullet = Regex("^[-*+]\\s+(.*)").find(t)
            val numbered = Regex("^(\\d+)[.)]\\s+(.*)").find(t)
            when {
                heading != null -> withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = accent)) {
                    inline(heading.groupValues[2], code)
                }
                Regex("^(-{3,}|\\*{3,}|_{3,})$").matches(t) -> append("────────")
                bullet != null -> {
                    append("  ".repeat(indent) + "•  ")
                    inline(bullet.groupValues[1], code)
                }
                numbered != null -> {
                    append("  ".repeat(indent) + numbered.groupValues[1] + ".  ")
                    inline(numbered.groupValues[2], code)
                }
                t.startsWith(">") -> withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = accent.copy(alpha = 0.85f))) {
                    append("▍ ")
                    inline(t.removePrefix(">").trimStart(), code)
                }
                else -> inline(line, code)
            }
        }
        if (n < lines.lastIndex) append('\n')
    }
}

/** Una línea: negrita, cursiva, código, tachado y links. */
private fun AnnotatedString.Builder.inline(s: String, code: SpanStyle) {
    var i = 0
    val plain = StringBuilder()
    fun flush() {
        if (plain.isNotEmpty()) {
            append(plain.toString())
            plain.clear()
        }
    }
    while (i < s.length) {
        val rest = s.substring(i)
        // `código`
        if (s[i] == '`') {
            val end = s.indexOf('`', i + 1)
            if (end > i + 1) {
                flush()
                withStyle(code) { append(s.substring(i + 1, end)) }
                i = end + 1
                continue
            }
        }
        // **negrita** / __negrita__
        if (rest.startsWith("**") || rest.startsWith("__")) {
            val mark = rest.substring(0, 2)
            val end = s.indexOf(mark, i + 2)
            if (end > i + 2) {
                flush()
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { inline(s.substring(i + 2, end), code) }
                i = end + 2
                continue
            }
        }
        // ~~tachado~~
        if (rest.startsWith("~~")) {
            val end = s.indexOf("~~", i + 2)
            if (end > i + 2) {
                flush()
                withStyle(SpanStyle(textDecoration = androidx.compose.ui.text.style.TextDecoration.LineThrough)) { inline(s.substring(i + 2, end), code) }
                i = end + 2
                continue
            }
        }
        // *cursiva* / _cursiva_ (no dentro de palabras con _ como nombres_de_variables)
        if ((s[i] == '*' || s[i] == '_') && i + 1 < s.length && !s[i + 1].isWhitespace()) {
            val c = s[i]
            val prevOk = i == 0 || !s[i - 1].isLetterOrDigit()
            val end = s.indexOf(c, i + 1)
            if (prevOk && end > i + 1 && !s[end - 1].isWhitespace() && (end + 1 >= s.length || !s[end + 1].isLetterOrDigit())) {
                flush()
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { inline(s.substring(i + 1, end), code) }
                i = end + 1
                continue
            }
        }
        // [texto](url) → texto
        if (s[i] == '[') {
            val close = s.indexOf("](", i + 1)
            val paren = if (close > 0) s.indexOf(')', close + 2) else -1
            if (close > i && paren > close) {
                flush()
                withStyle(SpanStyle(textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline)) { inline(s.substring(i + 1, close), code) }
                i = paren + 1
                continue
            }
        }
        plain.append(s[i])
        i++
    }
    flush()
}
