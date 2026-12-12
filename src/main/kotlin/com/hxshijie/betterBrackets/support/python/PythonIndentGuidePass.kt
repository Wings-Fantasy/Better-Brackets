package com.hxshijie.betterBrackets.support.python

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
 * Python 语言代码分析高亮 Pass（包含垂直缩进引导线与当前作用域高亮）。
 */
class PythonIndentGuidePass(
    project: Project,
    editor: Editor,
    psiFile: PsiFile
) : BaseIndentGuidePass(project, editor, psiFile) {

    override val spec: IndentGuidePassSpec get() = Companion

    companion object : IndentGuidePassSpec {

        override val useExplicitLineRange: Boolean = true
        override val checkLineIndent: Boolean = false

        override fun isIndentGuideEnabled(state: BetterBracketsState): Boolean =
            state.isPythonEnabled && state.isPythonIndentGuideEnabled

        override fun isScopeEnabled(state: BetterBracketsState): Boolean =
            state.isPythonEnabled && state.isPythonScopeEnabled

        override fun computeStamp(editor: EditorEx, state: BetterBracketsState): Long {
            val isIndentEnabled = isIndentGuideEnabled(state)
            val isScopeEnabled = isScopeEnabled(state)
            if (!isIndentEnabled && !isScopeEnabled) return -1L

            val colorHash = (state.pythonCurlyColors.hashCode().toLong() shl 32) xor
                (state.pythonSquareColors.hashCode().toLong() shl 16) xor
                state.pythonRoundColors.hashCode().toLong()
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

            val curlyColors = state.pythonCurlyColors
            val document = editor.document
            val tabSize = EditorUtil.getTabSize(editor).coerceAtLeast(1)

            val descriptors = ArrayList<IndentGuideDescriptor>()
            val lineInfos = ArrayList<IndentLineInfo>()
            val scopeInfos = ArrayList<ScopeInfo>()
            val seenBlocks = HashSet<Triple<Int, Int, Int>>()
            val seenScopes = HashSet<Pair<Int, Int>>()

            psiFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    progress?.checkCanceled()

                    if (element.firstChild == null || element is PsiComment || element is PsiWhiteSpace) {
                        return
                    }

                    if (isStatementBlock(element)) {
                        val headerNode = element.parent
                        if (headerNode != null && headerNode !is PsiFile) {
                            val headerStartOffset = findHeaderStartOffset(headerNode)
                            val blockEndOffset = trimTrailingWhitespace(
                                document,
                                element.textRange.startOffset,
                                element.textRange.endOffset
                            )
                            if (headerStartOffset < blockEndOffset) {
                                val depth = calculateStructuralDepth(element)
                                val color = getColorForDepth(depth, curlyColors)
                                val headerLine = document.getLineNumber(headerStartOffset)
                                val colonLine = findBlockHeaderColonLine(element, headerLine, document)
                                val lastLine = document.getLineNumber((blockEndOffset - 1).coerceAtLeast(headerStartOffset))

                                if (isScopeEnabled) {
                                    val activeStart = document.getLineStartOffset(headerLine)
                                    val activeRange = TextRange(activeStart, blockEndOffset)
                                    val highlightRange = TextRange(headerStartOffset, blockEndOffset)
                                    if (seenScopes.add(Pair(highlightRange.startOffset, highlightRange.endOffset))) {
                                        scopeInfos.add(ScopeInfo(activeRange, highlightRange, color))
                                    }
                                }

                                if (isIndentEnabled && colonLine < lastLine) {
                                    val indentColumn = getLineIndentColumn(document, headerLine, tabSize)
                                    val endLine = minOf(document.lineCount, lastLine + 1)
                                    val blockKey = Triple(colonLine, endLine, indentColumn)
                                    if (seenBlocks.add(blockKey)) {
                                        val descriptor = IndentGuideDescriptor(indentColumn, colonLine, endLine)
                                        val endOffset = if (endLine < document.lineCount) {
                                            document.getLineStartOffset(endLine)
                                        } else {
                                            document.textLength
                                        }
                                        val textRange = TextRange(document.getLineStartOffset(colonLine), endOffset)
                                        descriptors.add(descriptor)
                                        lineInfos.add(IndentLineInfo(textRange, descriptor, color))
                                    }
                                }
                            }
                        }
                    }

                    val bracePair = PythonBraceSupport.findDirectBracePair(element)
                    if (bracePair != null) {
                        val (lToken, rToken, bracketType) = bracePair
                        val startOffset = lToken.textRange.startOffset
                        val endOffset = rToken.textRange.endOffset
                        val startLine = document.getLineNumber(startOffset)
                        val endLine = document.getLineNumber(rToken.textRange.startOffset)

                        if (startLine + 1 < endLine) {
                            val depth = calculateStructuralDepth(element)
                            val colors = PythonBraceSupport.getBracketColors(bracketType, state)
                            val color = getColorForDepth(depth, colors)

                            if (isScopeEnabled && startOffset < endOffset) {
                                val range = TextRange(startOffset, endOffset)
                                if (seenScopes.add(Pair(range.startOffset, range.endOffset))) {
                                    scopeInfos.add(ScopeInfo(range, range, color))
                                }
                            }

                            if (isIndentEnabled) {
                                val declarationLine = findBraceDeclarationLine(element, lToken, document)
                                val hostIndent = getLineIndentColumn(document, declarationLine, tabSize)
                                val lIndent = getLineIndentColumn(document, startLine, tabSize)
                                val indentColumn = minOf(hostIndent, lIndent)

                                val blockKey = Triple(startLine, endLine, indentColumn)
                                if (seenBlocks.add(blockKey)) {
                                    val descriptor = IndentGuideDescriptor(indentColumn, startLine, endLine)
                                    val textRange = TextRange(
                                        document.getLineStartOffset(startLine),
                                        document.getLineEndOffset(endLine)
                                    )
                                    descriptors.add(descriptor)
                                    lineInfos.add(IndentLineInfo(textRange, descriptor, color))
                                }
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

        private fun isStatementBlock(element: PsiElement): Boolean {
            val elementType = element.node?.elementType?.toString() ?: ""
            return elementType == "Py:STATEMENT_LIST" || element.javaClass.simpleName.startsWith("PyStatementList")
        }

        private fun findHeaderStartOffset(headerNode: PsiElement): Int {
            var child: PsiElement? = headerNode.firstChild
            while (child != null) {
                val type = child.node?.elementType?.toString() ?: ""
                if (child !is PsiWhiteSpace && child !is PsiComment && type != "Py:DECORATOR_LIST") {
                    return child.textRange.startOffset
                }
                child = child.nextSibling
            }
            return headerNode.textRange.startOffset
        }

        private fun findBlockHeaderColonLine(stmtList: PsiElement, fallbackLine: Int, document: Document): Int {
            var prev = stmtList.prevSibling
            while (prev != null) {
                if (prev !is PsiWhiteSpace && prev !is PsiComment) {
                    val type = prev.node?.elementType?.toString() ?: ""
                    if (type == "Py:COLON" || prev.text == ":") {
                        return document.getLineNumber(prev.textRange.startOffset)
                    }
                    return document.getLineNumber((prev.textRange.endOffset - 1).coerceAtLeast(prev.textRange.startOffset))
                }
                prev = prev.prevSibling
            }
            return fallbackLine
        }

        private fun findBraceDeclarationLine(element: PsiElement, lToken: PsiElement, document: Document): Int {
            val lLine = document.getLineNumber(lToken.textRange.startOffset)
            var current: PsiElement? = element
            while (current != null && current !is PsiFile) {
                val type = current.node?.elementType?.toString() ?: ""
                if (type == "Py:ASSIGNMENT_STATEMENT" ||
                    type == "Py:RETURN_STATEMENT" ||
                    type == "Py:CALL_EXPRESSION" ||
                    type == "Py:FUNCTION_DECLARATION" ||
                    type == "Py:CLASS_DECLARATION" ||
                    type == "Py:WITH_STATEMENT" ||
                    type == "Py:IF_STATEMENT" ||
                    type == "Py:FOR_STATEMENT" ||
                    type == "Py:WHILE_STATEMENT" ||
                    type == "Py:FROM_IMPORT_STATEMENT"
                ) {
                    val line = document.getLineNumber(current.textRange.startOffset)
                    if (line <= lLine) {
                        return line
                    }
                }
                if (isStatementBlock(current)) {
                    break
                }
                current = current.parent
            }
            return minOf(document.getLineNumber(element.textRange.startOffset), lLine)
        }

        private fun calculateStructuralDepth(container: PsiElement): Int {
            var depth = 0
            var current: PsiElement? = container.parent
            while (current != null && current !is PsiFile) {
                if (isStatementBlock(current) || PythonBraceSupport.isBraceContainer(current)) {
                    depth++
                }
                current = current.parent
            }
            return depth
        }
    }
}
