package com.hxshijie.betterBrackets.support.sql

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

/**
 * SQL 语言代码分析高亮 Pass（包含垂直缩进引导线与当前作用域高亮）。
 */
class SqlIndentGuidePass(
    project: Project,
    editor: Editor,
    psiFile: PsiFile
) : BaseIndentGuidePass(project, editor, psiFile) {

    override val spec: IndentGuidePassSpec get() = Companion

    companion object : IndentGuidePassSpec {

        override val useExplicitLineRange: Boolean = true

        override fun isIndentGuideEnabled(state: BetterBracketsState): Boolean =
            state.isSqlEnabled && state.isSqlIndentGuideEnabled

        override fun isScopeEnabled(state: BetterBracketsState): Boolean =
            state.isSqlEnabled && state.isSqlScopeEnabled

        override fun computeStamp(editor: EditorEx, state: BetterBracketsState): Long {
            val isIndentEnabled = isIndentGuideEnabled(state)
            val isScopeEnabled = isScopeEnabled(state)
            if (!isIndentEnabled && !isScopeEnabled) return -1L

            val colorHash = state.sqlRoundColors.hashCode().toLong() shl 32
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

            val colors = state.sqlRoundColors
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

                    if (element is PsiComment || element.firstChild == null) {
                        return
                    }

                    val parenPairs = SqlBraceSupport.findDirectParenPairs(element)
                    for ((lParen, rParen) in parenPairs) {
                        val startOffset = lParen.textRange.startOffset
                        val endOffset = rParen.textRange.endOffset
                        if (startOffset !in 0..<endOffset || endOffset > document.textLength) {
                            continue
                        }

                        val startLine = document.getLineNumber(startOffset)
                        val endLine = document.getLineNumber(rParen.textRange.startOffset)
                        val depth = SqlBraceSupport.calculateAstDepth(lParen)
                        val color = getColorForDepth(depth, colors)

                        if (isScopeEnabled) {
                            val range = TextRange(startOffset, endOffset)
                            if (seenScopes.add(Pair(range.startOffset, range.endOffset))) {
                                scopeInfos.add(ScopeInfo(range, color))
                            }
                        }

                        if (isIndentEnabled && startLine + 1 < endLine) {
                            val declarationLine = findDeclarationLine(element, lParen, document)
                            val hostIndent = getLineIndentColumn(document, declarationLine, tabSize)
                            val lParenIndent = getLineIndentColumn(document, startLine, tabSize)
                            val indentColumn = minOf(hostIndent, lParenIndent)
                            val rParenIndent = getLineIndentColumn(document, endLine, tabSize)
                            val effectiveEndLine = if (rParenIndent > indentColumn) {
                                minOf(document.lineCount, endLine + 1)
                            } else {
                                endLine
                            }

                            val key = Triple(startLine, effectiveEndLine, indentColumn)
                            if (seenBlocks.add(key)) {
                                val descriptor = IndentGuideDescriptor(indentColumn, startLine, effectiveEndLine)
                                val rangeStartOffset = document.getLineStartOffset(startLine + 1)
                                val rangeEndOffset = if (effectiveEndLine < document.lineCount) {
                                    document.getLineEndOffset(effectiveEndLine)
                                } else {
                                    document.textLength
                                }
                                val textRange = TextRange(
                                    rangeStartOffset,
                                    maxOf(rangeStartOffset, rangeEndOffset)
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

        private fun findDeclarationLine(element: PsiElement, lParen: PsiElement, document: Document): Int {
            val lParenLine = document.getLineNumber(lParen.textRange.startOffset)
            val elementType = element.node?.elementType?.toString() ?: ""
            val host = when {
                elementType.endsWith("LIST") -> {
                    val parent = element.parent
                    if (parent != null && parent !is PsiFile) parent else element
                }
                else -> element
            }
            val hostStartOffset = host.textRange?.startOffset ?: return lParenLine
            val hostLine = document.getLineNumber(hostStartOffset.coerceIn(0, document.textLength))
            return minOf(hostLine, lParenLine)
        }
    }
}
