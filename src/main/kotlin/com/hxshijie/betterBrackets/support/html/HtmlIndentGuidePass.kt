package com.hxshijie.betterBrackets.support.html

import com.hxshijie.betterBrackets.core.highlighter.BaseIndentGuidePass
import com.hxshijie.betterBrackets.core.highlighter.IndentGuidePassSpec
import com.hxshijie.betterBrackets.settings.BetterBracketsState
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
import com.intellij.psi.xml.XmlAttribute
import com.intellij.psi.xml.XmlAttributeValue
import com.intellij.psi.xml.XmlFile
import com.intellij.psi.xml.XmlTag
import com.intellij.psi.xml.XmlText
import com.intellij.xml.util.XmlTagUtil

/**
 * HTML/XML 语言代码分析高亮 Pass（包含垂直缩进引导线与当前作用域高亮）。
 */
class HtmlIndentGuidePass(
    project: Project,
    editor: Editor,
    psiFile: XmlFile
) : BaseIndentGuidePass(project, editor, psiFile) {

    override val spec: IndentGuidePassSpec get() = Companion

    companion object : IndentGuidePassSpec {

        override fun isIndentGuideEnabled(state: BetterBracketsState): Boolean =
            state.isHtmlEnabled && state.isHtmlIndentGuideEnabled

        override fun isScopeEnabled(state: BetterBracketsState): Boolean =
            state.isHtmlEnabled && state.isHtmlScopeEnabled

        override fun computeStamp(editor: EditorEx, state: BetterBracketsState): Long {
            val isIndentEnabled = isIndentGuideEnabled(state)
            val isScopeEnabled = isScopeEnabled(state)
            val isTagTextEnabled = state.isHtmlEnabled && state.isHtmlTagTextEnabled
            if (!isIndentEnabled && !isScopeEnabled && !isTagTextEnabled) return -1L

            val colorHash = state.htmlTagColors.hashCode().toLong() shl 32
            val flags = (if (isIndentEnabled) 1L else 0L) or
                (if (isScopeEnabled) 2L else 0L) or
                (if (isTagTextEnabled) 4L else 0L)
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
            val isTagTextEnabled = state.isHtmlEnabled && state.isHtmlTagTextEnabled

            if (!isIndentEnabled && !isScopeEnabled && !isTagTextEnabled) {
                return CollectResult(emptyList(), emptyList(), emptyList(), emptyList(), stamp = stamp)
            }

            val colors = state.htmlTagColors
            val document = editor.document
            val tabSize = EditorUtil.getTabSize(editor).coerceAtLeast(1)

            val descriptors = ArrayList<IndentGuideDescriptor>()
            val lineInfos = ArrayList<IndentLineInfo>()
            val scopeInfos = ArrayList<ScopeInfo>()
            val tagHighlightInfos = ArrayList<TagHighlightInfo>()
            val seenBlocks = HashSet<Triple<Int, Int, Int>>()

            psiFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    progress?.checkCanceled()

                    if (element.firstChild == null ||
                        element is PsiComment ||
                        element is PsiWhiteSpace ||
                        element is XmlText ||
                        element is XmlAttribute ||
                        element is XmlAttributeValue
                    ) {
                        return
                    }

                    if (element is XmlTag) {
                        val startTagRange = XmlTagUtil.getStartTagRange(element)
                        val endTagRange = XmlTagUtil.getEndTagRange(element)

                        val depth = HtmlBraceSupport.calculateAstDepth(element)
                        val color = getColorForDepth(depth, colors)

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
                    }

                    super.visitElement(element)
                }
            })

            lineInfos.sortWith { a, b -> compareRanges(a.range, b.range) }
            tagHighlightInfos.sortWith { a, b -> compareRanges(a.range, b.range) }
            descriptors.sortBy { it.startLine }

            return CollectResult(descriptors, lineInfos, scopeInfos, tagHighlightInfos, stamp = stamp)
        }
    }
}
