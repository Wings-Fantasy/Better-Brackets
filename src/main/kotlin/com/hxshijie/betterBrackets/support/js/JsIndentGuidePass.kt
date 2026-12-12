package com.hxshijie.betterBrackets.support.js

import com.hxshijie.betterBrackets.core.highlighter.BaseIndentGuidePass
import com.hxshijie.betterBrackets.core.highlighter.IndentGuidePassSpec
import com.hxshijie.betterBrackets.settings.BetterBracketsState
import com.intellij.lang.javascript.JSTokenTypes
import com.intellij.lang.javascript.psi.*
import com.intellij.lang.javascript.psi.ecmal4.JSClass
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
 * JavaScript 语言代码分析高亮 Pass（包含垂直缩进引导线与当前作用域高亮）。
 */
class JsIndentGuidePass(
    project: Project,
    editor: Editor,
    psiFile: JSFile
) : BaseIndentGuidePass(project, editor, psiFile) {

    override val spec: IndentGuidePassSpec get() = Companion

    companion object : IndentGuidePassSpec {

        override fun isIndentGuideEnabled(state: BetterBracketsState): Boolean =
            state.isJsEnabled && state.isJsIndentGuideEnabled

        override fun isScopeEnabled(state: BetterBracketsState): Boolean =
            state.isJsEnabled && state.isJsScopeEnabled

        override fun computeStamp(editor: EditorEx, state: BetterBracketsState): Long {
            val isIndentEnabled = isIndentGuideEnabled(state)
            val isScopeEnabled = isScopeEnabled(state)
            if (!isIndentEnabled && !isScopeEnabled) return -1L

            val colorHash = state.jsCurlyColors.hashCode().toLong() shl 32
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

            val colors = state.jsCurlyColors
            val document = editor.document
            val tabSize = EditorUtil.getTabSize(editor).coerceAtLeast(1)

            val descriptors = ArrayList<IndentGuideDescriptor>()
            val lineInfos = ArrayList<IndentLineInfo>()
            val scopeInfos = ArrayList<ScopeInfo>()
            val seenBlocks = HashSet<Triple<Int, Int, Int>>()

            psiFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    progress?.checkCanceled()

                    if (element.firstChild == null || element is PsiComment || element is PsiWhiteSpace) {
                        return
                    }

                    val braces = findBraces(element)
                    if (braces != null) {
                        val (lBrace, rBrace) = braces
                        val startOffset = lBrace.textOffset
                        val endOffset = rBrace.textRange.endOffset
                        val startLine = document.getLineNumber(startOffset)
                        val endLine = document.getLineNumber(rBrace.textOffset)

                        val depth = JsBraceSupport.calculateAstDepth(lBrace)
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
            val (lToken, rToken) = when (element) {
                is JSBlockStatement,
                is JSObjectLiteralExpression,
                is JSClass,
                is JSSwitchStatement -> Pair(JSTokenTypes.LBRACE, JSTokenTypes.RBRACE)
                else -> return null
            }
            val l = element.node.findChildByType(lToken)?.psi ?: return null
            val r = element.node.findChildByType(rToken)?.psi ?: return null
            return Pair(l, r)
        }

        private fun findDeclarationLine(element: PsiElement, lBrace: PsiElement, document: Document): Int {
            val host = when (element) {
                is JSBlockStatement -> when (val p = element.parent) {
                    is JSFunction -> p
                    is JSIfStatement -> p
                    is JSLoopStatement -> p
                    is JSCatchBlock -> p
                    is JSTryStatement -> p
                    else -> p ?: element
                }
                is JSObjectLiteralExpression -> {
                    val p = element.parent
                    if (p is JSVariable || p is JSProperty || p is JSAssignmentExpression) p else element
                }
                is JSClass -> element
                is JSSwitchStatement -> element
                else -> element
            }
            val hostLine = document.getLineNumber(host.textOffset)
            val lBraceLine = document.getLineNumber(lBrace.textOffset)
            return minOf(hostLine, lBraceLine)
        }
    }
}
