package com.hxshijie.betterBrackets.support.yaml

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
import org.jetbrains.yaml.YAMLTokenTypes
import org.jetbrains.yaml.psi.YAMLFile
import org.jetbrains.yaml.psi.YAMLKeyValue
import org.jetbrains.yaml.psi.YAMLScalar
import org.jetbrains.yaml.psi.YAMLSequenceItem

/**
 * YAML 语言代码分析高亮 Pass（包含垂直缩进引导线与当前作用域高亮）。
 */
class YamlIndentGuidePass(
    project: Project,
    editor: Editor,
    psiFile: YAMLFile
) : BaseIndentGuidePass(project, editor, psiFile) {

    override val spec: IndentGuidePassSpec get() = Companion

    companion object : IndentGuidePassSpec {

        override val useExplicitLineRange: Boolean = true
        override val checkLineIndent: Boolean = false

        override fun isIndentGuideEnabled(state: BetterBracketsState): Boolean =
            state.isYamlEnabled && state.isYamlIndentGuideEnabled

        override fun isScopeEnabled(state: BetterBracketsState): Boolean =
            state.isYamlEnabled && state.isYamlScopeEnabled

        override fun computeStamp(editor: EditorEx, state: BetterBracketsState): Long {
            val isIndentEnabled = isIndentGuideEnabled(state)
            val isScopeEnabled = isScopeEnabled(state)
            if (!isIndentEnabled && !isScopeEnabled) return -1L

            val colorHash = (state.yamlCurlyColors.hashCode().toLong() shl 16) xor
                state.yamlSquareColors.hashCode().toLong()
            val flags = (if (isIndentEnabled) 1L else 0L) or (if (isScopeEnabled) 2L else 0L)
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
            if (!isIndentEnabled && !isScopeEnabled) {
                return CollectResult(emptyList(), emptyList(), emptyList(), stamp = stamp)
            }

            val curlyColors = state.yamlCurlyColors
            val squareColors = state.yamlSquareColors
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

                    if (element.firstChild == null ||
                        element is PsiComment ||
                        element is PsiWhiteSpace ||
                        element is YAMLScalar
                    ) {
                        return
                    }

                    if (element is YAMLKeyValue) {
                        val key = element.key
                        val value = element.value
                        if (key != null) {
                            val depth = calculateStructuralDepth(element)
                            val color = getColorForDepth(depth, curlyColors)
                            val keyRange = key.textRange

                            val startLine = document.getLineNumber(keyRange.startOffset)
                            val valEndOffset = if (value != null) {
                                (value.textRange.endOffset - 1).coerceAtLeast(value.textRange.startOffset)
                            } else {
                                keyRange.endOffset
                            }
                            val lastLine = document.getLineNumber(valEndOffset)

                            if (isScopeEnabled) {
                                val blockEndOffset = minOf(
                                    element.textRange.endOffset,
                                    document.getLineEndOffset(lastLine)
                                )
                                if (keyRange.startOffset < blockEndOffset) {
                                    val blockRange = TextRange(keyRange.startOffset, blockEndOffset)
                                    if (seenScopes.add(Pair(blockRange.startOffset, blockRange.endOffset))) {
                                        scopeInfos.add(ScopeInfo(blockRange, blockRange, color))
                                    }
                                }
                            }

                            if (isIndentEnabled && value != null && startLine < lastLine) {
                                val indentColumn = getLineIndentColumn(document, startLine, tabSize)
                                val endLine = minOf(document.lineCount, lastLine + 1)
                                val blockKey = Triple(startLine, endLine, indentColumn)
                                if (seenBlocks.add(blockKey)) {
                                    val descriptor = IndentGuideDescriptor(indentColumn, startLine, endLine)
                                    val endOffset = if (endLine < document.lineCount) {
                                        document.getLineStartOffset(endLine)
                                    } else {
                                        document.textLength
                                    }
                                    val textRange = TextRange(document.getLineStartOffset(startLine), endOffset)
                                    descriptors.add(descriptor)
                                    lineInfos.add(IndentLineInfo(textRange, descriptor, color))
                                }
                            }
                        }
                    }

                    if (element is YAMLSequenceItem) {
                        val range = element.textRange
                        val depth = calculateStructuralDepth(element)
                        val color = getColorForDepth(depth, squareColors)

                        val itemStartLine = document.getLineNumber(range.startOffset)
                        val itemLastLine = document.getLineNumber((range.endOffset - 1).coerceAtLeast(range.startOffset))

                        if (isScopeEnabled && itemStartLine < itemLastLine) {
                            val itemEndOffset = minOf(range.endOffset, document.getLineEndOffset(itemLastLine))
                            if (range.startOffset < itemEndOffset) {
                                val blockRange = TextRange(range.startOffset, itemEndOffset)
                                if (seenScopes.add(Pair(blockRange.startOffset, blockRange.endOffset))) {
                                    scopeInfos.add(ScopeInfo(blockRange, blockRange, color))
                                }
                            }
                        }

                        if (isIndentEnabled && itemStartLine < itemLastLine) {
                            val indentColumn = getLineIndentColumn(document, itemStartLine, tabSize)
                            val endLine = minOf(document.lineCount, itemLastLine + 1)
                            val blockKey = Triple(itemStartLine, endLine, indentColumn)
                            if (seenBlocks.add(blockKey)) {
                                val descriptor = IndentGuideDescriptor(indentColumn, itemStartLine, endLine)
                                val endOffset = if (endLine < document.lineCount) {
                                    document.getLineStartOffset(endLine)
                                } else {
                                    document.textLength
                                }
                                val textRange = TextRange(document.getLineStartOffset(itemStartLine), endOffset)
                                descriptors.add(descriptor)
                                lineInfos.add(IndentLineInfo(textRange, descriptor, color))
                            }
                        }
                    }

                    val node = element.node
                    if (node != null) {
                        val lBrace = node.findChildByType(YAMLTokenTypes.LBRACE)
                        val rBrace = node.findChildByType(YAMLTokenTypes.RBRACE)
                        if (lBrace != null && rBrace != null) {
                            val range = TextRange(lBrace.startOffset, rBrace.startOffset + rBrace.textLength)
                            val depth = YamlBraceSupport.calculateAstDepth(lBrace.psi)
                            val color = getColorForDepth(depth, curlyColors)

                            if (isScopeEnabled && range.startOffset < range.endOffset) {
                                if (seenScopes.add(Pair(range.startOffset, range.endOffset))) {
                                    scopeInfos.add(ScopeInfo(range, range, color))
                                }
                            }

                            if (isIndentEnabled) {
                                val startLine = document.getLineNumber(lBrace.startOffset)
                                val endLine = document.getLineNumber(rBrace.startOffset)
                                if (startLine + 1 < endLine) {
                                    val indentColumn = getLineIndentColumn(document, startLine, tabSize)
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

                        val lBracket = node.findChildByType(YAMLTokenTypes.LBRACKET)
                        val rBracket = node.findChildByType(YAMLTokenTypes.RBRACKET)
                        if (lBracket != null && rBracket != null) {
                            val range = TextRange(lBracket.startOffset, rBracket.startOffset + rBracket.textLength)
                            val depth = YamlBraceSupport.calculateAstDepth(lBracket.psi)
                            val color = getColorForDepth(depth, squareColors)

                            if (isScopeEnabled && range.startOffset < range.endOffset) {
                                if (seenScopes.add(Pair(range.startOffset, range.endOffset))) {
                                    scopeInfos.add(ScopeInfo(range, range, color))
                                }
                            }

                            if (isIndentEnabled) {
                                val startLine = document.getLineNumber(lBracket.startOffset)
                                val endLine = document.getLineNumber(rBracket.startOffset)
                                if (startLine + 1 < endLine) {
                                    val indentColumn = getLineIndentColumn(document, startLine, tabSize)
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
                    }

                    super.visitElement(element)
                }
            })

            lineInfos.sortWith { a, b -> compareRanges(a.range, b.range) }
            descriptors.sortBy { it.startLine }

            return CollectResult(descriptors, lineInfos, scopeInfos, stamp = stamp)
        }

        fun calculateStructuralDepth(element: PsiElement): Int {
            var depth = 0
            var current: PsiElement? = element.parent
            while (current != null && current !is YAMLFile) {
                if (current is YAMLKeyValue || current is YAMLSequenceItem ||
                    current.node?.findChildByType(YAMLTokenTypes.LBRACE) != null ||
                    current.node?.findChildByType(YAMLTokenTypes.LBRACKET) != null
                ) {
                    depth++
                }
                current = current.parent
            }
            return depth
        }
    }
}
