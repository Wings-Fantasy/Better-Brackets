package com.hxshijie.betterBrackets.support.python

import com.hxshijie.betterBrackets.core.BraceMatch
import com.hxshijie.betterBrackets.core.BracePairProvider
import com.hxshijie.betterBrackets.core.highlighter.IndentGuidePassSpec
import com.hxshijie.betterBrackets.settings.BetterBracketsState
import com.intellij.codeHighlighting.TextEditorHighlightingPass
import com.intellij.openapi.editor.Editor
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile

/**
 * Python 括号类型枚举。
 */
enum class BracketType {
    PARENTHESES, // ()
    BRACKETS,    // []
    BRACES       // {}
}

/**
 * Python 语言成对括号提取与深度计算提供器。
 */
class PythonBraceSupport : BracePairProvider {

    override val languageId: String = "PYTHON"

    override fun isSupported(file: PsiFile): Boolean = isPythonFile(file)

    override fun getIndentGuidePassSpec(): IndentGuidePassSpec = PythonIndentGuidePass

    override fun createIndentGuidePass(file: PsiFile, editor: Editor): TextEditorHighlightingPass? {
        return if (isSupported(file)) PythonIndentGuidePass(file.project, editor, file) else null
    }

    override fun isEnabled(state: BetterBracketsState): Boolean = state.isPythonEnabled

    override fun findBraceMatch(element: PsiElement, state: BetterBracketsState): BraceMatch? {
        if (element.firstChild != null || element.textLength != 1) return null
        if (!isEnabled(state)) return null

        val bracketType = getBracketType(element) ?: return null
        if (!isBracketTypeEnabled(bracketType, state)) {
            return null
        }

        if (!isBracePairClosed(element, bracketType)) {
            return null
        }

        val depth = calculateAstDepth(element)
        val colors = getBracketColors(bracketType, state)
        return BraceMatch(depth, colors)
    }

    override fun findBraceDepth(element: PsiElement): Int? {
        val state = BetterBracketsState.instance
        return findBraceMatch(element, state)?.depth
    }

    companion object {

        fun isPythonFile(file: PsiFile): Boolean {
            val langId = file.language.id
            val fileTypeName = file.fileType.name
            val className = file.javaClass.simpleName

            return langId.equals("Python", ignoreCase = true) ||
                fileTypeName.equals("Python", ignoreCase = true) ||
                className == "PyFileImpl"
        }

        private fun isBracketTypeEnabled(bracketType: BracketType, state: BetterBracketsState): Boolean {
            return when (bracketType) {
                BracketType.PARENTHESES -> state.isPythonRoundEnabled
                BracketType.BRACKETS -> state.isPythonSquareEnabled
                BracketType.BRACES -> state.isPythonCurlyEnabled
            }
        }

        fun getBracketColors(bracketType: BracketType, state: BetterBracketsState): List<String> {
            return when (bracketType) {
                BracketType.PARENTHESES -> state.pythonRoundColors
                BracketType.BRACKETS -> state.pythonSquareColors
                BracketType.BRACES -> state.pythonCurlyColors
            }
        }

        fun getBracketType(element: PsiElement): BracketType? {
            if (element.firstChild != null || element.textLength != 1) return null
            val tokenType = element.node?.elementType?.toString() ?: return null
            val text = element.text

            return when {
                isLeftParen(tokenType, text) || isRightParen(tokenType, text) -> BracketType.PARENTHESES
                isLeftBracket(tokenType, text) || isRightBracket(tokenType, text) -> BracketType.BRACKETS
                isLeftBrace(tokenType, text) || isRightBrace(tokenType, text) ||
                    isFStringLeftBrace(tokenType, text) || isFStringRightBrace(tokenType, text) -> BracketType.BRACES
                else -> null
            }
        }

        private fun isLeftParen(tokenType: String, text: String): Boolean =
            tokenType == "Py:LPAR" || (text == "(" && tokenType.endsWith("LPAR"))

        private fun isRightParen(tokenType: String, text: String): Boolean =
            tokenType == "Py:RPAR" || (text == ")" && tokenType.endsWith("RPAR"))

        private fun isLeftBracket(tokenType: String, text: String): Boolean =
            tokenType == "Py:LBRACKET" || (text == "[" && tokenType.endsWith("LBRACKET"))

        private fun isRightBracket(tokenType: String, text: String): Boolean =
            tokenType == "Py:RBRACKET" || (text == "]" && tokenType.endsWith("RBRACKET"))

        private fun isLeftBrace(tokenType: String, text: String): Boolean =
            tokenType == "Py:LBRACE" || (text == "{" && tokenType.endsWith("LBRACE"))

        private fun isRightBrace(tokenType: String, text: String): Boolean =
            tokenType == "Py:RBRACE" || (text == "}" && tokenType.endsWith("RBRACE"))

        private fun isFStringLeftBrace(tokenType: String, text: String): Boolean =
            tokenType == "Py:FSTRING_FRAGMENT_START" || (text == "{" && tokenType.endsWith("FSTRING_FRAGMENT_START"))

        private fun isFStringRightBrace(tokenType: String, text: String): Boolean =
            tokenType == "Py:FSTRING_FRAGMENT_END" || (text == "}" && tokenType.endsWith("FSTRING_FRAGMENT_END"))

        /**
         * 检查当前括号所在的容器节点是否已闭合。
         */
        private fun isBracePairClosed(token: PsiElement, bracketType: BracketType): Boolean {
            val parent = token.parent ?: return false
            val tokenType = token.node?.elementType?.toString() ?: return false
            val text = token.text

            return when (bracketType) {
                BracketType.PARENTHESES -> {
                    hasDirectChild(parent) { t, txt -> isLeftParen(t, txt) } &&
                        hasDirectChild(parent) { t, txt -> isRightParen(t, txt) }
                }
                BracketType.BRACKETS -> {
                    hasDirectChild(parent) { t, txt -> isLeftBracket(t, txt) } &&
                        hasDirectChild(parent) { t, txt -> isRightBracket(t, txt) }
                }
                BracketType.BRACES -> {
                    if (isFStringLeftBrace(tokenType, text) || isFStringRightBrace(tokenType, text)) {
                        hasDirectChild(parent) { t, txt -> isFStringLeftBrace(t, txt) } &&
                            hasDirectChild(parent) { t, txt -> isFStringRightBrace(t, txt) }
                    } else {
                        hasDirectChild(parent) { t, txt -> isLeftBrace(t, txt) } &&
                            hasDirectChild(parent) { t, txt -> isRightBrace(t, txt) }
                    }
                }
            }
        }

        private inline fun hasDirectChild(
            parent: PsiElement,
            predicate: (tokenType: String, text: String) -> Boolean
        ): Boolean {
            var child = parent.firstChild
            while (child != null) {
                if (child.firstChild == null) {
                    val t = child.node?.elementType?.toString() ?: ""
                    if (predicate(t, child.text)) {
                        return true
                    }
                }
                child = child.nextSibling
            }
            return false
        }

        /**
         * 回溯 PSI 树统计括号嵌套深度（从 0 开始）。
         */
        fun calculateAstDepth(element: PsiElement): Int {
            var depth = 0
            var current: PsiElement? = element.parent

            while (current != null && current !is PsiFile) {
                if (isBraceContainer(current)) {
                    depth++
                }
                current = current.parent
            }

            return if (depth > 0) depth - 1 else 0
        }

        /**
         * 判断语法节点是否为直接承载括号的容器节点。
         */
        fun isBraceContainer(psi: PsiElement): Boolean {
            var child = psi.firstChild
            while (child != null) {
                if (child.firstChild == null) {
                    val tokenType = child.node?.elementType?.toString() ?: ""
                    val text = child.text
                    if (isLeftParen(tokenType, text) ||
                        isLeftBracket(tokenType, text) ||
                        isLeftBrace(tokenType, text) ||
                        isFStringLeftBrace(tokenType, text)
                    ) {
                        return true
                    }
                }
                child = child.nextSibling
            }
            return false
        }

        fun findDirectBracePair(element: PsiElement): Triple<PsiElement, PsiElement, BracketType>? {
            var lParen: PsiElement? = null
            var rParen: PsiElement? = null
            var lBracket: PsiElement? = null
            var rBracket: PsiElement? = null
            var lBrace: PsiElement? = null
            var rBrace: PsiElement? = null
            var lFBrace: PsiElement? = null
            var rFBrace: PsiElement? = null

            var child = element.firstChild
            while (child != null) {
                if (child.firstChild == null) {
                    val tokenType = child.node?.elementType?.toString() ?: ""
                    val text = child.text
                    when {
                        isLeftParen(tokenType, text) && lParen == null -> lParen = child
                        isRightParen(tokenType, text) -> rParen = child
                        isLeftBracket(tokenType, text) && lBracket == null -> lBracket = child
                        isRightBracket(tokenType, text) -> rBracket = child
                        isLeftBrace(tokenType, text) && lBrace == null -> lBrace = child
                        isRightBrace(tokenType, text) -> rBrace = child
                        isFStringLeftBrace(tokenType, text) && lFBrace == null -> lFBrace = child
                        isFStringRightBrace(tokenType, text) -> rFBrace = child
                    }
                }
                child = child.nextSibling
            }

            return when {
                lBrace != null && rBrace != null -> Triple(lBrace, rBrace, BracketType.BRACES)
                lFBrace != null && rFBrace != null -> Triple(lFBrace, rFBrace, BracketType.BRACES)
                lBracket != null && rBracket != null -> Triple(lBracket, rBracket, BracketType.BRACKETS)
                lParen != null && rParen != null -> Triple(lParen, rParen, BracketType.PARENTHESES)
                else -> null
            }
        }
    }
}
