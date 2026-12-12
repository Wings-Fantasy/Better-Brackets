package com.hxshijie.betterBrackets.support.cpp

import com.hxshijie.betterBrackets.core.highlighter.BaseIndentGuidePass
import com.hxshijie.betterBrackets.core.highlighter.IndentGuidePassSpec
import com.hxshijie.betterBrackets.settings.BetterBracketsState
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.IndentGuideDescriptor
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.util.EditorUtil
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.PsiWhiteSpace

/**
 * C/C++ 语言代码分析高亮 Pass（包含垂直缩进引导线与当前作用域高亮）。
 */
class CppIndentGuidePass(
    project: Project,
    editor: Editor,
    psiFile: PsiFile
) : BaseIndentGuidePass(project, editor, psiFile) {

    override val spec: IndentGuidePassSpec get() = Companion

    companion object : IndentGuidePassSpec {

        override val sortScopeByActiveLength: Boolean = false

        override fun isIndentGuideEnabled(state: BetterBracketsState): Boolean =
            CppSupportUtil.isCppSupportedEnvironment() && state.isCppEnabled && state.isCppIndentGuideEnabled

        override fun isScopeEnabled(state: BetterBracketsState): Boolean =
            CppSupportUtil.isCppSupportedEnvironment() && state.isCppEnabled && state.isCppScopeEnabled

        override fun computeStamp(editor: EditorEx, state: BetterBracketsState): Long {
            val isIndentEnabled = isIndentGuideEnabled(state)
            val isScopeEnabled = isScopeEnabled(state)
            if (!isIndentEnabled && !isScopeEnabled) return -1L

            val colorHash = state.cppCurlyColors.hashCode().toLong() shl 32
            val flags = (if (isIndentEnabled) 1L else 0L) or (if (isScopeEnabled) 2L else 0L)
            return buildStamp(editor, colorHash, flags)
        }

        override fun collectInformation(
            editor: EditorEx,
            psiFile: PsiFile,
            progress: ProgressIndicator?,
            state: BetterBracketsState,
            stamp: Long
        ): CollectResult {
            val isIndentEnabled = isIndentGuideEnabled(state)
            val isScopeEnabled = isScopeEnabled(state)
            if (!isIndentEnabled && !isScopeEnabled) {
                return CollectResult(emptyList(), emptyList(), emptyList(), stamp = stamp)
            }

            val document = editor.document
            val tabSize = EditorUtil.getTabSize(editor).coerceAtLeast(1)

            val descriptors = ArrayList<IndentGuideDescriptor>()
            val lineInfos = ArrayList<IndentLineInfo>()
            val scopeInfos = ArrayList<ScopeInfo>()
            val seenBlocks = HashSet<Triple<Int, Int, Int>>()
            val seenScopeRanges = HashSet<Pair<Int, Int>>()

            val colors = state.cppCurlyColors

            psiFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    progress?.checkCanceled()

                    if (element.firstChild == null || element is PsiComment || element is PsiWhiteSpace) {
                        return
                    }

                    val simpleName = element.javaClass.simpleName
                    if (simpleName.contains("Comment", ignoreCase = true) ||
                        simpleName.contains("StringLiteral", ignoreCase = true) ||
                        simpleName.contains("IncludeDirective", ignoreCase = true)
                    ) {
                        return
                    }

                    val braces = findBlockBraces(element, simpleName)
                    if (braces != null) {
                        val (lBrace, rBrace) = braces
                        val startOffset = lBrace.textOffset
                        val endOffset = rBrace.textRange.endOffset
                        val lBraceLine = document.getLineNumber(startOffset)
                        val rBraceLine = document.getLineNumber(rBrace.textOffset)

                        val depth = CppBraceSupport.calculateAstDepth(lBrace, CppBracketType.BRACES)
                        val color = getColorForDepth(depth, colors)

                        val declLine = findDeclarationLine(element, lBrace, document)
                        val declIndent = getLineIndentColumn(document, declLine, tabSize)
                        val lBraceIndent = getLineIndentColumn(document, lBraceLine, tabSize)
                        val rBraceIndent = getLineIndentColumn(document, rBraceLine, tabSize)

                        if (isScopeEnabled && startOffset < endOffset) {
                            if (seenScopeRanges.add(Pair(startOffset, endOffset))) {
                                val activeStart = minOf(document.getLineStartOffset(declLine), startOffset)
                                val activeRange = TextRange(activeStart, endOffset)
                                val highlightRange = TextRange(startOffset, endOffset)
                                scopeInfos.add(ScopeInfo(activeRange, highlightRange, color))
                            }
                        }

                        if (isIndentEnabled && lBraceLine + 1 < rBraceLine) {
                            val indentColumn = when {
                                rBraceIndent > 0 && declIndent > 0 -> minOf(rBraceIndent, declIndent)
                                rBraceIndent > 0 -> rBraceIndent
                                declIndent > 0 -> declIndent
                                else -> lBraceIndent
                            }

                            val guideStartLine = if (declLine in 0 until lBraceLine && declIndent == indentColumn) {
                                declLine
                            } else {
                                lBraceLine
                            }

                            val key = Triple(guideStartLine, rBraceLine, indentColumn)
                            if (seenBlocks.add(key)) {
                                val descriptor = IndentGuideDescriptor(indentColumn, guideStartLine, rBraceLine)
                                val textRange = TextRange(
                                    document.getLineStartOffset(guideStartLine),
                                    document.getLineEndOffset(rBraceLine)
                                )
                                descriptors.add(descriptor)
                                lineInfos.add(IndentLineInfo(textRange, descriptor, color))
                            }
                        }
                    }

                    super.visitElement(element)
                }
            })

            lineInfos.sortWith { a, b -> compareRanges(a.range, b.range) }
            descriptors.sortBy { it.startLine }

            return CollectResult(descriptors, lineInfos, scopeInfos, stamp = stamp)
        }

        private fun findBlockBraces(element: PsiElement, simpleName: String = element.javaClass.simpleName): Pair<PsiElement, PsiElement>? {
            val elementTypeStr = element.node?.elementType?.toString() ?: ""

            if (CppSupportUtil.isStatementOrDefinitionContainer(simpleName, elementTypeStr)) {
                return null
            }

            var lBrace: PsiElement? = null
            var rBrace: PsiElement? = null

            var child: PsiElement? = element.firstChild
            while (child != null) {
                if (child.textLength == 1 && child.textMatches("{")) {
                    lBrace = child
                    break
                }
                child = child.nextSibling
            }

            child = element.lastChild
            while (child != null) {
                if (child.textLength == 1 && child.textMatches("}")) {
                    rBrace = child
                    break
                }
                child = child.prevSibling
            }

            return if (lBrace != null && rBrace != null) Pair(lBrace, rBrace) else null
        }

        private fun startsWithKeywordAt(chars: CharSequence, offset: Int, keyword: String): Boolean {
            if (offset < 0 || offset + keyword.length > chars.length) return false
            for (i in keyword.indices) {
                if (chars[offset + i] != keyword[i]) return false
            }
            return true
        }

        private fun isBlankElement(element: PsiElement, chars: CharSequence): Boolean {
            if (element is PsiWhiteSpace) return true
            val range = element.textRange ?: return true
            val start = maxOf(0, range.startOffset)
            val end = minOf(chars.length, range.endOffset)
            for (i in start until end) {
                if (!chars[i].isWhitespace()) return false
            }
            return true
        }

        private fun findDeclarationLine(element: PsiElement, lBrace: PsiElement, document: Document): Int {
            val lBraceLine = document.getLineNumber(lBrace.textOffset)
            val chars = document.charsSequence

            val elemStartOffset = element.textRange.startOffset
            val elemStartLine = document.getLineNumber(elemStartOffset)
            if (elemStartLine <= lBraceLine && (lBraceLine - elemStartLine) in 0..15) {
                if (startsWithKeywordAt(chars, elemStartOffset, "class") ||
                    startsWithKeywordAt(chars, elemStartOffset, "struct") ||
                    startsWithKeywordAt(chars, elemStartOffset, "namespace") ||
                    startsWithKeywordAt(chars, elemStartOffset, "enum") ||
                    startsWithKeywordAt(chars, elemStartOffset, "template")
                ) {
                    return elemStartLine
                }
            }

            var prev = element.prevSibling
            while (prev != null && (prev is PsiComment ||
                    prev.javaClass.simpleName.contains("Comment", ignoreCase = true) ||
                    isBlankElement(prev, chars))
            ) {
                prev = prev.prevSibling
            }
            if (prev != null) {
                val prevStartLine = document.getLineNumber(prev.textRange.startOffset)
                val prevEndLine = document.getLineNumber(prev.textRange.endOffset)
                if (prevEndLine in prevStartLine..lBraceLine) {
                    return prevStartLine
                }
            }

            val parent = element.parent
            if (parent != null && !parent.javaClass.simpleName.contains("File", ignoreCase = true)) {
                val parentStartLine = document.getLineNumber(parent.textOffset)
                if (parentStartLine <= lBraceLine) {
                    val lineDiff = lBraceLine - parentStartLine
                    if (lineDiff in 0..5) {
                        return parentStartLine
                    }
                }
            }

            var scanLine = lBraceLine
            while (scanLine > 0) {
                val prevLine = scanLine - 1
                val lineStart = document.getLineStartOffset(prevLine)
                val lineEnd = document.getLineEndOffset(prevLine)
                val lineText = chars.subSequence(lineStart, lineEnd).toString().trim()
                if (lineText.isEmpty() || lineText.startsWith("//") || lineText.startsWith("/*") || lineText.endsWith("*/")) {
                    break
                }
                if (lineText.endsWith(";") && !lineText.contains("for") && !lineText.contains("if")) {
                    break
                }
                scanLine = prevLine
                if (lineText.startsWith("if") || lineText.startsWith("for") || lineText.startsWith("while") ||
                    lineText.startsWith("switch") || lineText.startsWith("catch") || lineText.startsWith("else")
                ) {
                    break
                }
            }
            return scanLine
        }
    }
}
