package com.hxshijie.betterBrackets.support.kotlin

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
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.psi.*

/**
 * Kotlin 语言代码分析高亮 Pass（包含垂直缩进引导线与当前作用域高亮）。
 */
class KotlinIndentGuidePass(
    project: Project,
    editor: Editor,
    psiFile: KtFile
) : BaseIndentGuidePass(project, editor, psiFile) {

    override val spec: IndentGuidePassSpec get() = Companion

    companion object : IndentGuidePassSpec {

        override fun isIndentGuideEnabled(state: BetterBracketsState): Boolean =
            state.isKotlinEnabled && state.isKotlinIndentGuideEnabled

        override fun isScopeEnabled(state: BetterBracketsState): Boolean =
            state.isKotlinEnabled && state.isKotlinScopeEnabled

        override fun computeStamp(editor: EditorEx, state: BetterBracketsState): Long {
            val isIndentEnabled = isIndentGuideEnabled(state)
            val isScopeEnabled = isScopeEnabled(state)
            if (!isIndentEnabled && !isScopeEnabled) return -1L

            val colorHash = state.kotlinCurlyColors.hashCode().toLong() shl 32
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

            val colors = state.kotlinCurlyColors
            val document = editor.document
            val tabSize = EditorUtil.getTabSize(editor).coerceAtLeast(1)

            val descriptors = ArrayList<IndentGuideDescriptor>()
            val lineInfos = ArrayList<IndentLineInfo>()
            val scopeInfos = ArrayList<ScopeInfo>()
            val seenBlocks = HashSet<Triple<Int, Int, Int>>()

            psiFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    progress?.checkCanceled()

                    if (element.firstChild == null ||
                        element is PsiComment ||
                        element is PsiWhiteSpace ||
                        element is KtImportList ||
                        element is KtPackageDirective ||
                        element is KtConstantExpression
                    ) {
                        return
                    }

                    val braces = findBraces(element)
                    if (braces != null) {
                        val (lBrace, rBrace) = braces
                        val startOffset = lBrace.textOffset
                        val endOffset = rBrace.textRange.endOffset
                        val startLine = document.getLineNumber(startOffset)
                        val endLine = document.getLineNumber(rBrace.textOffset)

                        val depth = KotlinBraceSupport.calculateAstDepth(lBrace)
                        val color = getColorForDepth(depth, colors)

                        if (isScopeEnabled && startOffset < endOffset) {
                            scopeInfos.add(ScopeInfo(TextRange(startOffset, endOffset), color))
                        }

                        if (isIndentEnabled && startLine + 1 < endLine) {
                            val declarationLine = findDeclarationLine(element, lBrace, document)
                            val hostIndent = getLineIndentColumn(document, declarationLine, tabSize)
                            val lBraceIndent = getLineIndentColumn(document, startLine, tabSize)
                            val indentColumn = minOf(hostIndent, lBraceIndent)

                            val key = Triple(startLine, endLine, indentColumn)
                            if (seenBlocks.add(key)) {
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

                    super.visitElement(element)
                }
            })

            lineInfos.sortWith { a, b -> compareRanges(a.range, b.range) }
            descriptors.sortBy { it.startLine }

            return CollectResult(descriptors, lineInfos, scopeInfos, stamp = stamp)
        }

        private fun findBraces(element: PsiElement): Pair<PsiElement, PsiElement>? {
            return when (element) {
                is KtBlockExpression -> {
                    val l = element.lBrace ?: return null
                    val r = element.rBrace ?: return null
                    Pair(l, r)
                }
                is KtClassBody -> {
                    val l = element.lBrace ?: return null
                    val r = element.rBrace ?: return null
                    Pair(l, r)
                }
                is KtFunctionLiteral -> {
                    val l = element.lBrace
                    val r = element.rBrace ?: return null
                    Pair(l, r)
                }
                is KtWhenExpression -> {
                    val l = element.openBrace ?: return null
                    val r = element.closeBrace ?: return null
                    Pair(l, r)
                }
                else -> null
            }
        }

        private fun findDeclarationLine(element: PsiElement, lBrace: PsiElement, document: Document): Int {
            val host = when (element) {
                is KtBlockExpression -> {
                    val p = element.parent
                    when (p) {
                        is KtContainerNode -> p.parent ?: p
                        else -> p
                    }
                }
                is KtClassBody -> element.parent
                is KtFunctionLiteral -> {
                    val lambda = element.parent
                    if (lambda is KtLambdaExpression) {
                        PsiTreeUtil.getParentOfType(lambda, KtCallExpression::class.java) ?: lambda
                    } else {
                        element
                    }
                }
                else -> element
            }
            val hostLine = document.getLineNumber(host.textOffset)
            val lBraceLine = document.getLineNumber(lBrace.textOffset)
            return minOf(hostLine, lBraceLine)
        }
    }
}
