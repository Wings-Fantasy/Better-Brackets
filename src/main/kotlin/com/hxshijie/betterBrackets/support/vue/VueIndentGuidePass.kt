package com.hxshijie.betterBrackets.support.vue

import com.hxshijie.betterBrackets.core.highlighter.BaseIndentGuidePass
import com.hxshijie.betterBrackets.core.highlighter.IndentGuidePassSpec
import com.hxshijie.betterBrackets.settings.BetterBracketsState
import com.hxshijie.betterBrackets.support.css.CssBraceSupport
import com.hxshijie.betterBrackets.support.html.HtmlBraceSupport
import com.hxshijie.betterBrackets.support.js.JsBraceSupport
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
import com.intellij.psi.css.CssAtRule
import com.intellij.psi.css.CssBlock
import com.intellij.psi.css.CssElement
import com.intellij.psi.css.impl.CssElementTypes
import com.intellij.psi.xml.XmlTag
import com.intellij.xml.util.XmlTagUtil

/**
 * Vue 语言缩进引导线、作用域及标签高亮 Pass。
 */
class VueIndentGuidePass(
    project: Project,
    editor: Editor,
    psiFile: PsiFile
) : BaseIndentGuidePass(project, editor, psiFile) {

    override val spec: IndentGuidePassSpec get() = Companion

    companion object : IndentGuidePassSpec {

        override fun isIndentGuideEnabled(state: BetterBracketsState): Boolean =
            state.isVueEnabled && state.isVueIndentGuideEnabled

        override fun isScopeEnabled(state: BetterBracketsState): Boolean =
            state.isVueEnabled && state.isVueScopeEnabled

        override fun computeStamp(editor: EditorEx, state: BetterBracketsState): Long {
            val isIndentEnabled = isIndentGuideEnabled(state)
            val isScopeEnabled = isScopeEnabled(state)
            val isTagTextEnabled = state.isVueEnabled && state.isHtmlTagTextEnabled
            if (!isIndentEnabled && !isScopeEnabled && !isTagTextEnabled) return -1L

            val colorHash = (state.htmlTagColors.hashCode().toLong() shl 16) xor
                state.jsCurlyColors.hashCode().toLong() xor
                (state.cssCurlyColors.hashCode().toLong() shl 32)
            val flags = (if (isIndentEnabled) 1L else 0L) or
                (if (isScopeEnabled) 2L else 0L) or
                (if (isTagTextEnabled) 4L else 0L)
            return buildStamp(editor, colorHash shl 32, flags)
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
            val isTagTextEnabled = state.isVueEnabled && state.isHtmlTagTextEnabled

            if (!isIndentEnabled && !isScopeEnabled && !isTagTextEnabled) {
                return CollectResult(emptyList(), emptyList(), emptyList(), emptyList(), stamp = stamp)
            }

            val document = editor.document
            val tabSize = EditorUtil.getTabSize(editor).coerceAtLeast(1)

            val descriptors = ArrayList<IndentGuideDescriptor>()
            val lineInfos = ArrayList<IndentLineInfo>()
            val scopeInfos = ArrayList<ScopeInfo>()
            val tagHighlightInfos = ArrayList<TagHighlightInfo>()
            val seenBlocks = HashSet<Triple<Int, Int, Int>>()

            val htmlColors = state.htmlTagColors
            val jsColors = state.jsCurlyColors
            val cssColors = state.cssCurlyColors

            psiFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    progress?.checkCanceled()

                    if (element.firstChild == null || element is PsiComment || element is PsiWhiteSpace) {
                        return
                    }

                    if (element is XmlTag) {
                        val startTagRange = XmlTagUtil.getStartTagRange(element)
                        val endTagRange = XmlTagUtil.getEndTagRange(element)

                        val depth = HtmlBraceSupport.calculateAstDepth(element)
                        val color = getColorForDepth(depth, htmlColors)

                        if (isTagTextEnabled) {
                            val tagRanges = HtmlBraceSupport.extractTagRanges(element)
                            for (range in tagRanges) {
                                tagHighlightInfos.add(TagHighlightInfo(range, color))
                            }
                        }

                        if (isScopeEnabled) {
                            val startOffset = startTagRange?.startOffset ?: element.textRange.startOffset
                            val rawEndOffset = endTagRange?.endOffset ?: startTagRange?.endOffset ?: element.textRange.endOffset
                            val trimmedEndOffset = trimTrailingWhitespace(document, startOffset, rawEndOffset)
                            if (startOffset < trimmedEndOffset) {
                                scopeInfos.add(ScopeInfo(TextRange(startOffset, trimmedEndOffset), color))
                            }
                        }

                        if (isIndentEnabled && startTagRange != null && endTagRange != null && !element.isEmpty) {
                            val startLine = document.getLineNumber(startTagRange.startOffset)
                            val endLine = document.getLineNumber(endTagRange.startOffset)

                            if (startLine + 1 < endLine) {
                                val indentColumn = getLineIndentColumn(document, startLine, tabSize)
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
                    } else if (element is JSElement) {
                        val jsBraces = findJsBraces(element)
                        if (jsBraces != null) {
                            val (lBrace, rBrace) = jsBraces
                            val startOffset = lBrace.textOffset
                            val endOffset = rBrace.textRange.endOffset
                            val startLine = document.getLineNumber(startOffset)
                            val endLine = document.getLineNumber(rBrace.textOffset)

                            val offset = VueBraceSupport.getTagDepthOffset(lBrace)
                            val depth = JsBraceSupport.calculateAstDepth(lBrace) + offset
                            val color = getColorForDepth(depth, jsColors)

                            if (isScopeEnabled && startOffset < endOffset) {
                                scopeInfos.add(ScopeInfo(TextRange(startOffset, endOffset), color))
                            }

                            if (isIndentEnabled && startLine + 1 < endLine) {
                                val declarationLine = findJsDeclarationLine(element, lBrace, document)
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
                    } else if (element is CssElement) {
                        val cssBraces = findCssBraces(element)
                        if (cssBraces != null) {
                            val (lBrace, rBrace) = cssBraces
                            val startOffset = lBrace.textOffset
                            val endOffset = rBrace.textRange.endOffset
                            val startLine = document.getLineNumber(startOffset)
                            val endLine = document.getLineNumber(rBrace.textOffset)

                            val offset = VueBraceSupport.getTagDepthOffset(lBrace)
                            val depth = CssBraceSupport.calculateAstDepth(lBrace) + offset
                            val color = getColorForDepth(depth, cssColors)

                            if (isScopeEnabled && startOffset < endOffset) {
                                scopeInfos.add(ScopeInfo(TextRange(startOffset, endOffset), color))
                            }

                            if (isIndentEnabled && startLine + 1 < endLine) {
                                val declarationLine = findCssDeclarationLine(element, lBrace, document)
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
                    }

                    super.visitElement(element)
                }
            })

            lineInfos.sortWith { a, b -> compareRanges(a.range, b.range) }
            tagHighlightInfos.sortWith { a, b -> compareRanges(a.range, b.range) }
            descriptors.sortBy { it.startLine }

            return CollectResult(descriptors, lineInfos, scopeInfos, tagHighlightInfos, stamp = stamp)
        }

        private fun findJsBraces(element: PsiElement): Pair<PsiElement, PsiElement>? {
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

        private fun findJsDeclarationLine(element: PsiElement, lBrace: PsiElement, document: Document): Int {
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

        private fun findCssBraces(element: PsiElement): Pair<PsiElement, PsiElement>? {
            return when (element) {
                is CssBlock -> {
                    val l = element.lBrace ?: return null
                    val r = element.rBrace ?: return null
                    Pair(l, r)
                }
                is CssAtRule -> {
                    val l = element.node.findChildByType(CssElementTypes.CSS_LBRACE)?.psi ?: return null
                    val r = element.node.findChildByType(CssElementTypes.CSS_RBRACE)?.psi ?: return null
                    Pair(l, r)
                }
                else -> null
            }
        }

        private fun findCssDeclarationLine(element: PsiElement, lBrace: PsiElement, document: Document): Int {
            val host = when (element) {
                is CssBlock -> element.parent ?: element
                is CssAtRule -> element
                else -> element
            }
            val hostLine = document.getLineNumber(host.textOffset)
            val lBraceLine = document.getLineNumber(lBrace.textOffset)
            return minOf(hostLine, lBraceLine)
        }
    }
}
