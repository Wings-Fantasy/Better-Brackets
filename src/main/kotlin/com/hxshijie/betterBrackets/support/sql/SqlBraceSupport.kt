package com.hxshijie.betterBrackets.support.sql

import com.hxshijie.betterBrackets.core.BraceMatch
import com.hxshijie.betterBrackets.core.BracePairProvider
import com.hxshijie.betterBrackets.core.highlighter.IndentGuidePassSpec
import com.hxshijie.betterBrackets.settings.BetterBracketsState
import com.intellij.codeHighlighting.TextEditorHighlightingPass
import com.intellij.lang.Language
import com.intellij.openapi.editor.Editor
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile

/**
 * SQL 括号类型枚举。
 */
enum class BracketType {
    PARENTHESES // ()
}

/**
 * SQL 语言成对括号提取与嵌套深度计算提供器。
 */
class SqlBraceSupport : BracePairProvider {

    override val languageId: String = "SQL"

    override fun isSupported(file: PsiFile): Boolean = isSqlFile(file)

    override fun getIndentGuidePassSpec(): IndentGuidePassSpec = SqlIndentGuidePass

    override fun createIndentGuidePass(file: PsiFile, editor: Editor): TextEditorHighlightingPass? {
        return if (isSupported(file)) SqlIndentGuidePass(file.project, editor, file) else null
    }

    override fun isEnabled(state: BetterBracketsState): Boolean = state.isSqlEnabled

    override fun findBraceMatch(element: PsiElement, state: BetterBracketsState): BraceMatch? {
        if (element.firstChild != null || element.textLength != 1) return null
        if (!isEnabled(state)) return null

        val bracketType = getBracketType(element) ?: return null
        if (!isBracketTypeEnabled(bracketType, state)) {
            return null
        }

        if (!isBracePairClosed(element)) {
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

        fun isSqlFile(file: PsiFile): Boolean {
            if (isSqlLanguage(file.language)) {
                return true
            }
            val className = file.javaClass.name
            return className == "com.intellij.sql.psi.impl.SqlFileImpl" ||
                file.fileType.name.equals("SQL", ignoreCase = true)
        }

        fun isSqlLanguage(language: Language): Boolean {
            var current: Language? = language
            while (current != null) {
                if (current.id.equals("SQL", ignoreCase = true)) {
                    return true
                }
                current = current.baseLanguage
            }
            return false
        }

        private fun isBracketTypeEnabled(bracketType: BracketType, state: BetterBracketsState): Boolean {
            return when (bracketType) {
                BracketType.PARENTHESES -> state.isSqlRoundEnabled
            }
        }

        fun getBracketColors(bracketType: BracketType, state: BetterBracketsState): List<String> {
            return when (bracketType) {
                BracketType.PARENTHESES -> state.sqlRoundColors
            }
        }

        fun getBracketType(element: PsiElement): BracketType? {
            if (element.firstChild != null || element.textLength != 1 || element is PsiComment) return null
            return if (isLeftParen(element) || isRightParen(element)) {
                BracketType.PARENTHESES
            } else {
                null
            }
        }

        fun isLeftParen(element: PsiElement): Boolean {
            if (element.firstChild != null || element.textLength != 1 || element is PsiComment) return false
            if (!element.textMatches("(")) return false

            val tokenType = element.node?.elementType ?: return false
            val tokenLang = tokenType.language
            if (tokenLang != Language.ANY && !isSqlLanguage(tokenLang)) return false

            val typeName = tokenType.toString()
            return typeName == "(" ||
                typeName.endsWith("LEFT_PAREN") ||
                typeName.endsWith("LPAREN") ||
                typeName.endsWith("LPAR")
        }

        fun isRightParen(element: PsiElement): Boolean {
            if (element.firstChild != null || element.textLength != 1 || element is PsiComment) return false
            if (!element.textMatches(")")) return false

            val tokenType = element.node?.elementType ?: return false
            val tokenLang = tokenType.language
            if (tokenLang != Language.ANY && !isSqlLanguage(tokenLang)) return false

            val typeName = tokenType.toString()
            return typeName == ")" ||
                typeName.endsWith("RIGHT_PAREN") ||
                typeName.endsWith("RPAREN") ||
                typeName.endsWith("RPAR")
        }

        /**
         * 提取直接挂载在指定容器节点下且已完成闭合的圆括号对列表。
         */
        fun findDirectParenPairs(container: PsiElement): List<Pair<PsiElement, PsiElement>> {
            val openStack = ArrayDeque<PsiElement>()
            var pairs: MutableList<Pair<PsiElement, PsiElement>>? = null

            var child = container.firstChild
            while (child != null) {
                if (isLeftParen(child)) {
                    openStack.addLast(child)
                } else if (isRightParen(child)) {
                    val open = openStack.removeLastOrNull()
                    if (open != null) {
                        if (pairs == null) {
                            pairs = ArrayList(2)
                        }
                        pairs.add(Pair(open, child))
                    }
                }
                child = child.nextSibling
            }

            return pairs ?: emptyList()
        }

        /**
         * 检查当前括号在直接父节点内是否存在配对闭合括号。
         */
        private fun isBracePairClosed(token: PsiElement): Boolean {
            val parent = token.parent ?: return false
            return findDirectParenPairs(parent).any { (lParen, rParen) ->
                lParen === token || rParen === token
            }
        }

        /**
         * 回溯 PSI 树统计括号嵌套深度（从 0 开始）。
         */
        fun calculateAstDepth(element: PsiElement): Int {
            var depth = 0
            var current: PsiElement? = element.parent

            while (current != null && current !is PsiFile) {
                if (enclosesElementInParens(current, element)) {
                    depth++
                }
                current = current.parent
            }

            return if (depth > 0) depth - 1 else 0
        }

        /**
         * 判断节点下的直接圆括号区间是否包裹目标元素。
         */
        private fun enclosesElementInParens(container: PsiElement, element: PsiElement): Boolean {
            val elementRange = element.textRange ?: return false
            val openStack = ArrayDeque<PsiElement>()

            var child = container.firstChild
            while (child != null) {
                if (isLeftParen(child)) {
                    openStack.addLast(child)
                } else if (isRightParen(child)) {
                    val open = openStack.removeLastOrNull()
                    if (open != null) {
                        val openRange = open.textRange
                        val closeRange = child.textRange
                        if (openRange != null && closeRange != null &&
                            elementRange.startOffset >= openRange.startOffset &&
                            elementRange.endOffset <= closeRange.endOffset
                        ) {
                            return true
                        }
                    }
                }
                child = child.nextSibling
            }

            for (unclosed in openStack) {
                val openRange = unclosed.textRange
                if (openRange != null && elementRange.startOffset >= openRange.startOffset) {
                    return true
                }
            }

            return false
        }
    }
}
