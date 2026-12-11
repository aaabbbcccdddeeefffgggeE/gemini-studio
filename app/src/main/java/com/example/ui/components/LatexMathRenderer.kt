package com.example.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

/**
 * Converts LaTeX math expressions into clean, readable Compose [AnnotatedString]
 * with real superscripts/subscripts ([BaselineShift]) and mathematical Unicode symbols.
 */
object LatexMathRenderer {

    private val SYMBOL_MAP = mapOf(
        // Arrows & logic
        "Rightarrow" to "⇒",
        "implies" to "⇒",
        "Leftarrow" to "⇐",
        "Leftrightarrow" to "⇔",
        "iff" to "⇔",
        "rightarrow" to "→",
        "to" to "→",
        "leftarrow" to "←",
        "gets" to "←",
        "leftrightarrow" to "↔",
        "mapsto" to "↦",
        "uparrow" to "↑",
        "downarrow" to "↓",
        "forall" to "∀",
        "exists" to "∃",
        "nexists" to "∄",
        "neg" to "¬",
        "lnot" to "¬",
        "land" to "∧",
        "wedge" to "∧",
        "lor" to "∨",
        "vee" to "∨",
        "therefore" to "∴",
        "because" to "∵",
        "models" to "⊨",
        "vdash" to "⊢",

        // Relations
        "ge" to "≥",
        "geq" to "≥",
        "geqslant" to "≥",
        "le" to "≤",
        "leq" to "≤",
        "leqslant" to "≤",
        "neq" to "≠",
        "ne" to "≠",
        "approx" to "≈",
        "cong" to "≅",
        "equiv" to "≡",
        "sim" to "∼",
        "simeq" to "≃",
        "propto" to "∝",
        "ll" to "≪",
        "gg" to "≫",
        "in" to "∈",
        "notin" to "∉",
        "ni" to "∋",
        "subset" to "⊂",
        "subseteq" to "⊆",
        "supset" to "⊃",
        "supseteq" to "⊇",
        "nsubseteq" to "⊈",
        "cup" to "∪",
        "cap" to "∩",
        "setminus" to "∖",
        "emptyset" to "∅",
        "varnothing" to "∅",

        // Arithmetic & calculus
        "pm" to "±",
        "mp" to "∓",
        "cdot" to "·",
        "times" to "×",
        "div" to "÷",
        "ast" to "∗",
        "star" to "⋆",
        "circ" to "∘",
        "bullet" to "•",
        "oplus" to "⊕",
        "otimes" to "⊗",
        "infty" to "∞",
        "partial" to "∂",
        "nabla" to "∇",
        "sum" to "∑",
        "prod" to "∏",
        "coprod" to "∐",
        "int" to "∫",
        "iint" to "∬",
        "iiint" to "∭",
        "oint" to "∮",
        "prime" to "′",

        // Geometry & misc
        "angle" to "∠",
        "measuredangle" to "∡",
        "triangle" to "△",
        "square" to "□",
        "perp" to "⊥",
        "parallel" to "∥",
        "deg" to "°",
        "dots" to "…",
        "ldots" to "…",
        "cdots" to "⋯",
        "vdots" to "⋮",
        "ddots" to "⋱",
        "langle" to "⟨",
        "rangle" to "⟩",
        "lceil" to "⌈",
        "rceil" to "⌉",
        "lfloor" to "⌊",
        "rfloor" to "⌋",
        "mid" to "|",
        "nmid" to "∤",
        "aleph" to "ℵ",
        "hbar" to "ℏ",
        "ell" to "ℓ",
        "Re" to "ℜ",
        "Im" to "ℑ",
        "wp" to "℘",
        "checkmark" to "✓",

        // Number sets (when used bare like \R or via \mathbb)
        "R" to "ℝ",
        "N" to "ℕ",
        "Z" to "ℤ",
        "Q" to "ℚ",
        "C" to "ℂ",

        // Greek lowercase
        "alpha" to "α",
        "beta" to "β",
        "gamma" to "γ",
        "delta" to "δ",
        "epsilon" to "ε",
        "varepsilon" to "ε",
        "zeta" to "ζ",
        "eta" to "η",
        "theta" to "θ",
        "vartheta" to "ϑ",
        "iota" to "ι",
        "kappa" to "κ",
        "lambda" to "λ",
        "mu" to "μ",
        "nu" to "ν",
        "xi" to "ξ",
        "pi" to "π",
        "varpi" to "ϖ",
        "rho" to "ρ",
        "varrho" to "ϱ",
        "sigma" to "σ",
        "varsigma" to "ς",
        "tau" to "τ",
        "upsilon" to "υ",
        "phi" to "φ",
        "varphi" to "φ",
        "chi" to "χ",
        "psi" to "ψ",
        "omega" to "ω",

        // Greek uppercase
        "Gamma" to "Γ",
        "Delta" to "Δ",
        "Theta" to "Θ",
        "Lambda" to "Λ",
        "Xi" to "Ξ",
        "Pi" to "Π",
        "Sigma" to "Σ",
        "Upsilon" to "Υ",
        "Phi" to "Φ",
        "Psi" to "Ψ",
        "Omega" to "Ω"
    )

    private val UPRIGHT_FUNCTIONS = setOf(
        "sin", "cos", "tan", "cot", "sec", "csc",
        "tg", "ctg", "arcsin", "arccos", "arctan", "arctg", "arcctg",
        "sinh", "cosh", "tanh", "coth",
        "log", "ln", "lg", "exp", "lim", "limsup", "liminf",
        "max", "min", "sup", "inf", "arg", "det", "dim", "ker",
        "gcd", "lcm", "mod", "bmod", "pmod", "sgn", "deg"
    )

    private val BLACKBOARD_BOLD = mapOf(
        'R' to "ℝ", 'N' to "ℕ", 'Z' to "ℤ", 'Q' to "ℚ",
        'C' to "ℂ", 'P' to "ℙ", 'E' to "𝔼", 'F' to "𝔽", 'H' to "ℍ"
    )

    private val TEXT_COMMANDS = setOf(
        "text", "textrm", "textup", "textit", "textbf", "textsf", "texttt",
        "mathrm", "mathit", "mathbf", "mathsf", "mathcal", "operatorname", "mbox"
    )

    fun toAnnotatedString(
        rawLatex: String,
        baseFontSize: TextUnit = 16.sp,
        mathColor: Color = Color.Unspecified
    ): AnnotatedString = buildAnnotatedString {
        val cleaned = rawLatex.trim()
        if (cleaned.isEmpty()) return@buildAnnotatedString

        val style = if (mathColor != Color.Unspecified) {
            SpanStyle(color = mathColor)
        } else {
            SpanStyle()
        }
        withStyle(style) {
            renderExpression(cleaned, this, baseFontSize, inScript = false)
        }
    }

    fun toPlainText(rawLatex: String): String = toAnnotatedString(rawLatex).text

    private fun renderExpression(
        expr: String,
        builder: AnnotatedString.Builder,
        baseFontSize: TextUnit,
        inScript: Boolean
    ) {
        var i = 0
        while (i < expr.length) {
            val ch = expr[i]
            when {
                ch == ' ' || ch == '\t' -> {
                    builder.append(' ')
                    while (i < expr.length && (expr[i] == ' ' || expr[i] == '\t')) i++
                }

                ch == '\r' || ch == '\n' -> {
                    builder.append('\n')
                    i++
                }

                ch == '{' -> {
                    val (group, nextIdx) = readBracedGroup(expr, i)
                    renderExpression(group, builder, baseFontSize, inScript)
                    i = nextIdx
                }

                ch == '}' -> {
                    i++
                }

                ch == '^' || ch == '_' -> {
                    val isSuper = ch == '^'
                    val (arg, nextIdx) = readArgument(expr, i + 1)
                    if (isSuper && arg.trim() == "\\circ") {
                        builder.append('°')
                    } else if (isSuper && arg.trim() == "\\prime") {
                        builder.append('′')
                    } else if (arg.isNotEmpty()) {
                        val scriptSize = (baseFontSize.value * (if (inScript) 0.85f else 0.72f)).sp
                        val shift = if (isSuper) BaselineShift.Superscript else BaselineShift.Subscript
                        builder.withStyle(
                            SpanStyle(
                                fontSize = scriptSize,
                                baselineShift = shift
                            )
                        ) {
                            renderExpression(arg, builder, scriptSize, inScript = true)
                        }
                    }
                    i = nextIdx
                }

                ch == '-' -> {
                    // Use true mathematical minus for negative numbers and equations
                    builder.append('−')
                    i++
                }

                ch == '\\' -> {
                    i = handleCommand(expr, i, builder, baseFontSize, inScript)
                }

                ch == '&' -> {
                    builder.append("  ")
                    i++
                }

                else -> {
                    builder.append(ch)
                    i++
                }
            }
        }
    }

    private fun handleCommand(
        expr: String,
        backslashIndex: Int,
        builder: AnnotatedString.Builder,
        baseFontSize: TextUnit,
        inScript: Boolean
    ): Int {
        val next = backslashIndex + 1
        if (next >= expr.length) return next

        val first = expr[next]
        // Single-character escaped symbols like \\, \{, \}, \%, \, , \; , \: , \! , \|
        if (!first.isLetter()) {
            when (first) {
                '\\' -> builder.append('\n')
                ',', ':', ';', ' ' -> builder.append(' ')
                '!' -> Unit
                '|' -> builder.append('‖')
                '{', '}', '%', '$', '&', '#', '_' -> builder.append(first)
                else -> builder.append(first)
            }
            return next + 1
        }

        var end = next
        while (end < expr.length && expr[end].isLetter()) end++
        val cmd = expr.substring(next, end)

        // Skip optional whitespace after command before checking arguments
        var afterCmd = end
        while (afterCmd < expr.length && expr[afterCmd] == ' ') afterCmd++

        when {
            cmd == "left" || cmd == "right" || cmd == "big" || cmd == "Big" ||
                cmd == "bigg" || cmd == "Bigg" -> {
                if (afterCmd < expr.length) {
                    when (expr[afterCmd]) {
                        '.' -> return afterCmd + 1
                        '\\' -> return afterCmd // let next iteration parse e.g. \{ or \langle
                        else -> {
                            builder.append(expr[afterCmd])
                            return afterCmd + 1
                        }
                    }
                }
                return end
            }

            cmd == "sqrt" -> {
                var idx = afterCmd
                var indexArg: String? = null
                if (idx < expr.length && expr[idx] == '[') {
                    val (bracketContent, afterBracket) = readBracketGroup(expr, idx)
                    indexArg = bracketContent.trim()
                    idx = afterBracket
                    while (idx < expr.length && expr[idx] == ' ') idx++
                }
                val (radicand, afterArg) = readArgument(expr, idx)
                if (!indexArg.isNullOrEmpty()) {
                    val supSize = (baseFontSize.value * 0.68f).sp
                    builder.withStyle(
                        SpanStyle(
                            fontSize = supSize,
                            baselineShift = BaselineShift.Superscript
                        )
                    ) {
                        renderExpression(indexArg, builder, supSize, inScript = true)
                    }
                }
                builder.append('√')
                val trimmedRadicand = radicand.trim()
                if (trimmedRadicand.isNotEmpty()) {
                    if (isSimpleAtom(trimmedRadicand)) {
                        renderExpression(trimmedRadicand, builder, baseFontSize, inScript)
                    } else {
                        builder.append('(')
                        renderExpression(trimmedRadicand, builder, baseFontSize, inScript)
                        builder.append(')')
                    }
                }
                return afterArg
            }

            cmd == "frac" || cmd == "dfrac" || cmd == "tfrac" || cmd == "cfrac" -> {
                val (num, afterNum) = readArgument(expr, afterCmd)
                var idx2 = afterNum
                while (idx2 < expr.length && expr[idx2] == ' ') idx2++
                val (den, afterDen) = readArgument(expr, idx2)
                val cleanNum = num.trim()
                val cleanDen = den.trim()

                val unicodeVulgar = mapSimpleVulgarFraction(cleanNum, cleanDen)
                if (unicodeVulgar != null) {
                    builder.append(unicodeVulgar)
                } else {
                    val numNeedsParens = needsFractionParens(cleanNum)
                    val denNeedsParens = needsFractionParens(cleanDen)
                    if (numNeedsParens) builder.append('(')
                    renderExpression(cleanNum, builder, baseFontSize, inScript)
                    if (numNeedsParens) builder.append(')')
                    builder.append('/')
                    if (denNeedsParens) builder.append('(')
                    renderExpression(cleanDen, builder, baseFontSize, inScript)
                    if (denNeedsParens) builder.append(')')
                }
                return afterDen
            }

            cmd == "mathbb" -> {
                val (arg, afterArg) = readArgument(expr, afterCmd)
                val trimmed = arg.trim()
                if (trimmed.length == 1 && BLACKBOARD_BOLD.containsKey(trimmed[0])) {
                    builder.append(BLACKBOARD_BOLD.getValue(trimmed[0]))
                } else {
                    builder.withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        renderExpression(trimmed, builder, baseFontSize, inScript)
                    }
                }
                return afterArg
            }

            cmd in TEXT_COMMANDS -> {
                val (arg, afterArg) = readArgument(expr, afterCmd)
                val style = when (cmd) {
                    "textbf", "mathbf" -> SpanStyle(fontWeight = FontWeight.Bold)
                    "mathit", "textit" -> SpanStyle(fontStyle = FontStyle.Italic)
                    "texttt" -> SpanStyle(fontFamily = FontFamily.Monospace)
                    else -> SpanStyle(fontStyle = FontStyle.Normal)
                }
                builder.withStyle(style) {
                    builder.append(arg)
                }
                return afterArg
            }

            cmd == "boxed" || cmd == "fbox" -> {
                val (arg, afterArg) = readArgument(expr, afterCmd)
                builder.withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    renderExpression(arg, builder, baseFontSize, inScript)
                }
                return afterArg
            }

            cmd == "overline" || cmd == "bar" -> {
                val (arg, afterArg) = readArgument(expr, afterCmd)
                renderExpression(arg, builder, baseFontSize, inScript)
                if (arg.trim().length == 1) builder.append('\u0304')
                return afterArg
            }

            cmd == "hat" -> {
                val (arg, afterArg) = readArgument(expr, afterCmd)
                renderExpression(arg, builder, baseFontSize, inScript)
                if (arg.trim().length == 1) builder.append('\u0302')
                return afterArg
            }

            cmd == "dot" -> {
                val (arg, afterArg) = readArgument(expr, afterCmd)
                renderExpression(arg, builder, baseFontSize, inScript)
                if (arg.trim().length == 1) builder.append('\u0307')
                return afterArg
            }

            cmd == "ddot" -> {
                val (arg, afterArg) = readArgument(expr, afterCmd)
                renderExpression(arg, builder, baseFontSize, inScript)
                if (arg.trim().length == 1) builder.append('\u0308')
                return afterArg
            }

            cmd == "vec" -> {
                val (arg, afterArg) = readArgument(expr, afterCmd)
                renderExpression(arg, builder, baseFontSize, inScript)
                if (arg.trim().length == 1) builder.append('\u20D7')
                return afterArg
            }

            cmd == "begin" || cmd == "end" -> {
                val (envName, afterEnv) = readArgument(expr, afterCmd)
                if (cmd == "begin" && envName.trim() == "cases") {
                    builder.append("{ ")
                }
                return afterEnv
            }

            cmd == "quad" -> {
                builder.append("  ")
                return end
            }

            cmd == "qquad" -> {
                builder.append("    ")
                return end
            }

            cmd == "displaystyle" || cmd == "textstyle" || cmd == "limits" || cmd == "nolimits" -> {
                return end
            }

            SYMBOL_MAP.containsKey(cmd) -> {
                builder.append(SYMBOL_MAP.getValue(cmd))
                return end
            }

            cmd in UPRIGHT_FUNCTIONS -> {
                builder.append(cmd)
                return end
            }

            else -> {
                builder.append(cmd)
                return end
            }
        }
    }

    private fun readArgument(expr: String, startIndex: Int): Pair<String, Int> {
        var i = startIndex
        while (i < expr.length && expr[i] == ' ') i++
        if (i >= expr.length) return "" to i

        return when (expr[i]) {
            '{' -> readBracedGroup(expr, i)
            '\\' -> {
                // Single LaTeX command such as ^\circ or ^\prime
                var end = i + 1
                if (end < expr.length && expr[end].isLetter()) {
                    while (end < expr.length && expr[end].isLetter()) end++
                } else if (end < expr.length) {
                    end++
                }
                expr.substring(i, end) to end
            }
            else -> expr.substring(i, i + 1) to (i + 1)
        }
    }

    private fun readBracedGroup(expr: String, openBraceIndex: Int): Pair<String, Int> {
        var depth = 0
        var i = openBraceIndex
        while (i < expr.length) {
            when (expr[i]) {
                '\\' -> {
                    i += 2
                    continue
                }
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        return expr.substring(openBraceIndex + 1, i) to (i + 1)
                    }
                }
            }
            i++
        }
        return expr.substring(openBraceIndex + 1) to expr.length
    }

    private fun readBracketGroup(expr: String, openBracketIndex: Int): Pair<String, Int> {
        var depth = 0
        var i = openBracketIndex
        while (i < expr.length) {
            when (expr[i]) {
                '\\' -> {
                    i += 2
                    continue
                }
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) {
                        return expr.substring(openBracketIndex + 1, i) to (i + 1)
                    }
                }
            }
            i++
        }
        return expr.substring(openBracketIndex + 1) to expr.length
    }

    private fun isSimpleAtom(content: String): Boolean {
        if (content.isEmpty()) return true
        if (content.length <= 2 && content.all { it.isLetterOrDigit() }) return true
        if (content.startsWith("\\") && content.drop(1).all { it.isLetter() }) return true
        return false
    }

    private fun needsFractionParens(content: String): Boolean {
        if (content.isEmpty()) return false
        if (isSimpleAtom(content)) return false
        return content.any { it in setOf('+', '-', ' ', '=', '\\', '^', '_') }
    }

    private fun mapSimpleVulgarFraction(num: String, den: String): String? = when ("$num/$den") {
        "1/2" -> "½"
        "1/3" -> "⅓"
        "2/3" -> "⅔"
        "1/4" -> "¼"
        "3/4" -> "¾"
        "1/5" -> "⅕"
        "2/5" -> "⅖"
        "3/5" -> "⅗"
        "4/5" -> "⅘"
        "1/6" -> "⅙"
        "5/6" -> "⅚"
        "1/8" -> "⅛"
        "3/8" -> "⅜"
        "5/8" -> "⅝"
        "7/8" -> "⅞"
        else -> null
    }
}
