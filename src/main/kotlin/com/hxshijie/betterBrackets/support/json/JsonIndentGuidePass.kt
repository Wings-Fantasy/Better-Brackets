package com.hxshijie.betterBrackets.support.json

import com.hxshijie.betterBrackets.core.highlighter.BaseIndentGuidePass
import com.hxshijie.betterBrackets.core.highlighter.IndentGuidePassSpec
import com.hxshijie.betterBrackets.settings.BetterBracketsState
import com.intellij.json.JsonElementTypes
import com.intellij.json.psi.JsonArray
import com.intellij.json.psi.JsonFile
import com.intellij.json.psi.JsonLiteral
import com.intellij.json.psi.JsonObject
import com.intellij.json.psi.JsonProperty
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
 * JSON 语言代码分析高亮 Pass（包含垂直缩进引导线与当前作用域高亮）。
 */
class JsonIndentGuidePass(
    project: Project,
    editor: Editor,
    psiFile: JsonFile
) : BaseIndentGuidePass(project, editor, psiFile) {

    override val spec: IndentGuidePassSpec get() = Companion

    companion object : IndentGuidePassSpec {

        override fun isIndentGuideEnabled(state: BetterBracketsState): Boolean =
            state.isJsonEnabled && state.isJsonIndentGuideEnabled

        override fun isScopeEnabled(state: BetterBracketsState): Boolean =
            state.isJsonEnabled && state.isJsonScopeEnabled

        override fun computeStamp(editor: EditorEx, state: BetterBracketsState): Long {
            val isIndentEnabled = isIndentGuideEnabled(state)
            val isScopeEnabled = isScopeEnabled(state)
            if (!isIndentEnabled && !isScopeEnabled) return -1L

            val colorHash = (state.jsonCurlyColors.hashCode().toLong() shl 16) xor
                state.jsonSquareColors.hashCode().toLong()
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

            val curlyColors = state.jsonCurlyColors
            val squareColors = state.jsonSquareColors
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
                        element is JsonLiteral
                    ) {
                        return
                    }

                    if (element is JsonObject) {
                        val node = element.node
                        val lBrace = node?.findChildByType(JsonElementTypes.L_CURLY)
                        val rBrace = node?.findChildByType(JsonElementTypes.R_CURLY)
                        if (lBrace != null && rBrace != null) {
                            val startOffset = lBrace.startOffset
                            val endOffset = rBrace.startOffset + rBrace.textLength
                            val startLine = document.getLineNumber(startOffset)
                            val endLine = document.getLineNumber(rBrace.startOffset)
                            val depth = JsonBraceSupport.calculateAstDepth(lBrace.psi)
                            val color = getColorForDepth(depth, curlyColors)

                            if (isScopeEnabled && startOffset < endOffset) {
                                val range = TextRange(startOffset, endOffset)
                                if (seenScopes.add(Pair(range.startOffset, range.endOffset))) {
                                    scopeInfos.add(ScopeInfo(range, color))
                                }
                            }

                            if (isIndentEnabled && startLine + 1 < endLine) {
                                val declarationLine = findDeclarationLine(element, document)
                                val hostIndent = getLineIndentColumn(document, declarationLine, tabSize)
                                val lBraceIndent = getLineIndentColumn(document, startLine, tabSize)
                                val indentColumn = minOf(hostIndent, lBraceIndent)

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
                    } else if (element is JsonArray) {
                        val node = element.node
                        val lBracket = node?.findChildByType(JsonElementTypes.L_BRACKET)
                        val rBracket = node?.findChildByType(JsonElementTypes.R_BRACKET)
                        if (lBracket != null && rBracket != null) {
                            val startOffset = lBracket.startOffset
                            val endOffset = rBracket.startOffset + rBracket.textLength
                            val startLine = document.getLineNumber(startOffset)
                            val endLine = document.getLineNumber(rBracket.startOffset)
                            val depth = JsonBraceSupport.calculateAstDepth(lBracket.psi)
                            val color = getColorForDepth(depth, squareColors)

                            if (isScopeEnabled && startOffset < endOffset) {
                                val range = TextRange(startOffset, endOffset)
                                if (seenScopes.add(Pair(range.startOffset, range.endOffset))) {
                                    scopeInfos.add(ScopeInfo(range, color))
                                }
                            }

                            if (isIndentEnabled && startLine + 1 < endLine) {
                                val declarationLine = findDeclarationLine(element, document)
                                val hostIndent = getLineIndentColumn(document, declarationLine, tabSize)
                                val lBracketIndent = getLineIndentColumn(document, startLine, tabSize)
                                val indentColumn = minOf(hostIndent, lBracketIndent)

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

        private fun findDeclarationLine(element: PsiElement, document: Document): Int {
            val parent = element.parent
            return if (parent is JsonProperty) {
                document.getLineNumber(parent.textOffset)
            } else {
                document.getLineNumber(element.textOffset)
            }
        }
    }
}
