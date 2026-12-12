package com.hxshijie.betterBrackets.support.go

import com.hxshijie.betterBrackets.core.BraceMatch
import com.hxshijie.betterBrackets.core.BracePairProvider
import com.hxshijie.betterBrackets.core.highlighter.IndentGuidePassSpec
import com.hxshijie.betterBrackets.settings.BetterBracketsState
import com.intellij.codeHighlighting.TextEditorHighlightingPass
import com.intellij.lang.Language
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import java.util.PriorityQueue

/**
 * Go 括号类型枚举。
 */
enum class BracketType {
    PARENTHESES, // ()
    BRACKETS,    // []
    BRACES       // {}
}

/**
 * Go 语言成对括号提取与嵌套深度计算提供器。
 */
class GoBraceSupport : BracePairProvider {

    override val languageId: String = "GO"

    override fun isSupported(file: PsiFile): Boolean = isGoFile(file)

    override fun getIndentGuidePassSpec(): IndentGuidePassSpec = GoIndentGuidePass

    override fun createIndentGuidePass(file: PsiFile, editor: Editor): TextEditorHighlightingPass? {
        return if (isSupported(file)) GoIndentGuidePass(file.project, editor, file) else null
    }

    override fun isEnabled(state: BetterBracketsState): Boolean = state.isGoEnabled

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

        private data class RecoveryData(
            val closedOffsets: Set<Int>,
            val depthsByOffset: Map<Int, Int>
        )

        private data class BracketInterval(
            val openOffset: Int,
            val closeStartOffset: Int,
            val closeEndOffset: Int
        )

        fun isGoFile(file: PsiFile): Boolean {
            if (isGoLanguage(file.language)) {
                return true
            }
            val className = file.javaClass.name
            return className == "com.goide.psi.GoFile" ||
                className == "com.goide.psi.impl.GoFileImpl" ||
                file.fileType.name.equals("Go", ignoreCase = true)
        }

        fun isGoLanguage(language: Language): Boolean {
            var current: Language? = language
            while (current != null) {
                if (current.id.equals("go", ignoreCase = true)) {
                    return true
                }
                current = current.baseLanguage
            }
            return false
        }

        private fun isBracketTypeEnabled(bracketType: BracketType, state: BetterBracketsState): Boolean {
            return when (bracketType) {
                BracketType.PARENTHESES -> state.isGoRoundEnabled
                BracketType.BRACKETS -> state.isGoSquareEnabled
                BracketType.BRACES -> state.isGoCurlyEnabled
            }
        }

        fun getBracketColors(bracketType: BracketType, state: BetterBracketsState): List<String> {
            return when (bracketType) {
                BracketType.PARENTHESES -> state.goRoundColors
                BracketType.BRACKETS -> state.goSquareColors
                BracketType.BRACES -> state.goCurlyColors
            }
        }

        fun getBracketType(element: PsiElement): BracketType? {
            if (element.firstChild != null || element.textLength != 1 || element is PsiComment) return null
            val tokenType = element.node?.elementType ?: return null
            val tokenLang = tokenType.language
            if (tokenLang != Language.ANY && !isGoLanguage(tokenLang)) return null

            val typeName = tokenType.toString()
            val text = element.text
            return when {
                isLeftParen(typeName, text) || isRightParen(typeName, text) -> BracketType.PARENTHESES
                isLeftBracket(typeName, text) || isRightBracket(typeName, text) -> BracketType.BRACKETS
                isLeftBrace(typeName, text) || isRightBrace(typeName, text) -> BracketType.BRACES
                else -> null
            }
        }

        private fun isLeftParen(typeName: String, text: String): Boolean =
            text == "(" && (typeName == "(" || typeName.endsWith("LPAREN") || typeName.endsWith("LPAR"))

        private fun isRightParen(typeName: String, text: String): Boolean =
            text == ")" && (typeName == ")" || typeName.endsWith("RPAREN") || typeName.endsWith("RPAR"))

        private fun isLeftBracket(typeName: String, text: String): Boolean =
            text == "[" && (typeName == "[" || typeName.endsWith("LBRACK") || typeName.endsWith("LBRACKET"))

        private fun isRightBracket(typeName: String, text: String): Boolean =
            text == "]" && (typeName == "]" || typeName.endsWith("RBRACK") || typeName.endsWith("RBRACKET"))

        private fun isLeftBrace(typeName: String, text: String): Boolean =
            text == "{" && (typeName == "{" || typeName.endsWith("LBRACE"))

        private fun isRightBrace(typeName: String, text: String): Boolean =
            text == "}" && (typeName == "}" || typeName.endsWith("RBRACE"))

        /**
         * 提取直接挂载在指定容器节点下且已完成闭合的花括号对列表。
         */
        fun findDirectCurlyPairs(container: PsiElement): List<Pair<PsiElement, PsiElement>> {
            val openStack = ArrayDeque<PsiElement>()
            var pairs: MutableList<Pair<PsiElement, PsiElement>>? = null

            var child = container.firstChild
            while (child != null) {
                if (child.firstChild == null && child !is PsiComment) {
                    val tokenType = child.node?.elementType
                    if (tokenType != null) {
                        val tokenLang = tokenType.language
                        if (tokenLang == Language.ANY || isGoLanguage(tokenLang)) {
                            val typeName = tokenType.toString()
                            val text = child.text
                            if (isLeftBrace(typeName, text)) {
                                openStack.addLast(child)
                            } else if (isRightBrace(typeName, text)) {
                                val open = openStack.removeLastOrNull()
                                if (open != null) {
                                    if (pairs == null) {
                                        pairs = ArrayList(2)
                                    }
                                    pairs.add(Pair(open, child))
                                }
                            }
                        }
                    }
                }
                child = child.nextSibling
            }

            return pairs ?: emptyList()
        }

        /**
         * 检查当前括号是否存在配对闭合括号（优先直接父节点，若处于错误恢复子树则回退至整树栈匹配）。
         */
        private fun isBracePairClosed(token: PsiElement, bracketType: BracketType): Boolean {
            val parent = token.parent ?: return false
            if (isBracePairClosedDirect(parent, token, bracketType)) {
                return true
            }

            if (hasErrorRecovery(token) || hasDirectErrorChild(parent)) {
                val file = token.containingFile ?: return false
                val startOffset = token.textRange?.startOffset ?: return false
                return startOffset in getRecoveryData(file).closedOffsets
            }
            return false
        }

        private fun isBracePairClosedDirect(
            parent: PsiElement,
            token: PsiElement,
            bracketType: BracketType
        ): Boolean {
            val openStack = ArrayDeque<PsiElement>()
            var child = parent.firstChild
            while (child != null) {
                if (child.firstChild == null && child !is PsiComment) {
                    val tokenType = child.node?.elementType
                    if (tokenType != null) {
                        val tokenLang = tokenType.language
                        if (tokenLang == Language.ANY || isGoLanguage(tokenLang)) {
                            val typeName = tokenType.toString()
                            val text = child.text
                            val isOpen = when (bracketType) {
                                BracketType.PARENTHESES -> isLeftParen(typeName, text)
                                BracketType.BRACKETS -> isLeftBracket(typeName, text)
                                BracketType.BRACES -> isLeftBrace(typeName, text)
                            }
                            val isClose = when (bracketType) {
                                BracketType.PARENTHESES -> isRightParen(typeName, text)
                                BracketType.BRACKETS -> isRightBracket(typeName, text)
                                BracketType.BRACES -> isRightBrace(typeName, text)
                            }
                            if (isOpen) {
                                openStack.addLast(child)
                            } else if (isClose) {
                                val open = openStack.removeLastOrNull()
                                if (open != null && (open === token || child === token)) {
                                    return true
                                }
                            }
                        }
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
            if (hasErrorRecovery(element)) {
                val file = element.containingFile
                val startOffset = element.textRange?.startOffset
                if (file != null && startOffset != null) {
                    getRecoveryData(file).depthsByOffset[startOffset]?.let { return it }
                }
            }

            var depth = 0
            var current: PsiElement? = element.parent

            while (current != null && current !is PsiFile) {
                depth += countEnclosingBraces(current, element)
                current = current.parent
            }

            return if (depth > 0) depth - 1 else 0
        }

        private fun isDummyOrErrorElement(element: PsiElement?): Boolean {
            if (element == null) return false
            if (element is PsiErrorElement) return true
            val elementType = element.node?.elementType ?: return false
            return elementType.toString() == "DUMMY_BLOCK"
        }

        private fun hasDirectErrorChild(parent: PsiElement): Boolean {
            var child = parent.firstChild
            while (child != null) {
                if (isDummyOrErrorElement(child)) return true
                child = child.nextSibling
            }
            return false
        }

        private fun hasErrorRecovery(element: PsiElement): Boolean {
            var current: PsiElement? = element.parent
            while (current != null) {
                if (isDummyOrErrorElement(current) || hasDirectErrorChild(current)) return true
                current = current.parent
            }
            return false
        }

        private fun getRecoveryData(file: PsiFile): RecoveryData {
            return CachedValuesManager.getCachedValue(file) {
                CachedValueProvider.Result.create(computeRecoveryData(file), file)
            }
        }

        private fun computeRecoveryData(file: PsiFile): RecoveryData {
            val closedOffsets = HashSet<Int>()
            val intervals = ArrayList<BracketInterval>()
            val parenStack = ArrayDeque<Int>()
            val bracketStack = ArrayDeque<Int>()
            val braceStack = ArrayDeque<Int>()

            file.accept(object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    if (element is PsiComment) return
                    if (element.firstChild == null) {
                        val tokenType = element.node?.elementType ?: return
                        val tokenLang = tokenType.language
                        if (tokenLang != Language.ANY && !isGoLanguage(tokenLang)) return

                        val typeName = tokenType.toString()
                        val text = element.text
                        val range = element.textRange ?: return
                        when {
                            isLeftParen(typeName, text) -> parenStack.addLast(range.startOffset)
                            isRightParen(typeName, text) -> {
                                val open = parenStack.removeLastOrNull()
                                if (open != null) {
                                    closedOffsets.add(open)
                                    closedOffsets.add(range.startOffset)
                                    intervals.add(BracketInterval(open, range.startOffset, range.endOffset))
                                }
                            }
                            isLeftBracket(typeName, text) -> bracketStack.addLast(range.startOffset)
                            isRightBracket(typeName, text) -> {
                                val open = bracketStack.removeLastOrNull()
                                if (open != null) {
                                    while (parenStack.isNotEmpty() && parenStack.last() > open) {
                                        parenStack.removeLast()
                                    }
                                    closedOffsets.add(open)
                                    closedOffsets.add(range.startOffset)
                                    intervals.add(BracketInterval(open, range.startOffset, range.endOffset))
                                }
                            }
                            isLeftBrace(typeName, text) -> braceStack.addLast(range.startOffset)
                            isRightBrace(typeName, text) -> {
                                val open = braceStack.removeLastOrNull()
                                if (open != null) {
                                    while (parenStack.isNotEmpty() && parenStack.last() > open) {
                                        parenStack.removeLast()
                                    }
                                    while (bracketStack.isNotEmpty() && bracketStack.last() > open) {
                                        bracketStack.removeLast()
                                    }
                                    closedOffsets.add(open)
                                    closedOffsets.add(range.startOffset)
                                    intervals.add(BracketInterval(open, range.startOffset, range.endOffset))
                                }
                            }
                        }
                        return
                    }
                    super.visitElement(element)
                }
            })

            val fileEnd = (file.textRange?.endOffset ?: file.textLength) + 1
            for (open in parenStack) {
                intervals.add(BracketInterval(open, fileEnd, fileEnd))
            }
            for (open in bracketStack) {
                intervals.add(BracketInterval(open, fileEnd, fileEnd))
            }
            for (open in braceStack) {
                intervals.add(BracketInterval(open, fileEnd, fileEnd))
            }

            intervals.sortBy { it.openOffset }
            val depthsByOffset = HashMap<Int, Int>(closedOffsets.size)
            val activeCloseEnds = PriorityQueue<Int>()
            for (interval in intervals) {
                while (activeCloseEnds.isNotEmpty() && activeCloseEnds.peek() <= interval.openOffset) {
                    activeCloseEnds.poll()
                }
                val depth = activeCloseEnds.size
                if (interval.openOffset in closedOffsets) {
                    depthsByOffset[interval.openOffset] = depth
                    depthsByOffset[interval.closeStartOffset] = depth
                }
                activeCloseEnds.add(interval.closeEndOffset)
            }

            return RecoveryData(closedOffsets, depthsByOffset)
        }

        /**
         * 统计容器节点的直接括号区间包裹目标元素的层数。
         */
        private fun countEnclosingBraces(container: PsiElement, element: PsiElement): Int {
            val elementRange = element.textRange ?: return 0
            var count = 0
            val parenStack = ArrayDeque<PsiElement>()
            val bracketStack = ArrayDeque<PsiElement>()
            val braceStack = ArrayDeque<PsiElement>()

            var child = container.firstChild
            while (child != null) {
                if (child.firstChild == null && child !is PsiComment) {
                    val tokenType = child.node?.elementType
                    if (tokenType != null) {
                        val tokenLang = tokenType.language
                        if (tokenLang == Language.ANY || isGoLanguage(tokenLang)) {
                            val typeName = tokenType.toString()
                            val text = child.text
                            when {
                                isLeftParen(typeName, text) -> parenStack.addLast(child)
                                isRightParen(typeName, text) -> {
                                    val open = parenStack.removeLastOrNull()
                                    if (open != null && isEnclosed(elementRange, open, child)) count++
                                }
                                isLeftBracket(typeName, text) -> bracketStack.addLast(child)
                                isRightBracket(typeName, text) -> {
                                    val open = bracketStack.removeLastOrNull()
                                    if (open != null && isEnclosed(elementRange, open, child)) count++
                                }
                                isLeftBrace(typeName, text) -> braceStack.addLast(child)
                                isRightBrace(typeName, text) -> {
                                    val open = braceStack.removeLastOrNull()
                                    if (open != null && isEnclosed(elementRange, open, child)) count++
                                }
                            }
                        }
                    }
                }
                child = child.nextSibling
            }

            for (unclosed in parenStack) {
                val openRange = unclosed.textRange
                if (openRange != null && elementRange.startOffset >= openRange.startOffset) count++
            }
            for (unclosed in bracketStack) {
                val openRange = unclosed.textRange
                if (openRange != null && elementRange.startOffset >= openRange.startOffset) count++
            }
            for (unclosed in braceStack) {
                val openRange = unclosed.textRange
                if (openRange != null && elementRange.startOffset >= openRange.startOffset) count++
            }

            return count
        }

        private fun isEnclosed(
            elementRange: TextRange,
            open: PsiElement,
            close: PsiElement
        ): Boolean {
            val openRange = open.textRange ?: return false
            val closeRange = close.textRange ?: return false
            return elementRange.startOffset >= openRange.startOffset &&
                elementRange.endOffset <= closeRange.endOffset
        }
    }
}

