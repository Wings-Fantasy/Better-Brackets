package com.hxshijie.betterBrackets.support.go

import com.hxshijie.betterBrackets.core.ColorCalculator
import com.hxshijie.betterBrackets.core.highlighter.IndentGuideRenderer
import com.hxshijie.betterBrackets.settings.BetterBracketsState
import com.hxshijie.betterBrackets.settings.configurable.ui.BracketPreviewEditor
import com.intellij.codeHighlighting.TextEditorHighlightingPass
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.IndentGuideDescriptor
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.SoftWrap
import com.intellij.openapi.editor.VisualPosition
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.util.EditorUtil
import com.intellij.openapi.editor.impl.EditorImpl
import com.intellij.openapi.editor.impl.view.EditorPainter
import com.intellij.openapi.editor.impl.view.VisualLinesIterator
import com.intellij.openapi.editor.markup.*
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.Segment
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.ui.paint.LinePainter2D
import com.intellij.util.DocumentUtil
import java.awt.Color
import java.awt.Graphics
import java.awt.Graphics2D
import java.util.*
import kotlin.collections.ArrayList
import kotlin.collections.HashSet
import kotlin.math.max
import kotlin.math.min

/**
 * Go 语言代码分析高亮 Pass（包含垂直缩进引导线与当前作用域高亮）。
 */
class GoIndentGuidePass(
    project: Project,
    editor: Editor,
    private val psiFile: PsiFile
) : TextEditorHighlightingPass(project, editor.document, false), DumbAware {

    private val myEditor: EditorEx = editor as EditorEx
    @Volatile
    private var myResult: CollectResult? = null

    override fun doCollectInformation(progress: ProgressIndicator) {
        val currentStamp = nowStamp(myEditor)
        val stamp = myEditor.getUserData(LAST_TIME_INDENTS_BUILT)
        if (stamp != null && stamp == currentStamp) return

        myResult = collectInformation(myEditor, psiFile, progress, getState(myEditor), currentStamp)
    }

    override fun doApplyInformationToEditor() {
        val result = myResult ?: return
        applyInformationToEditor(myEditor, result)
    }

    data class IndentLineInfo(
        val range: TextRange,
        val descriptor: IndentGuideDescriptor,
        val color: Color
    )

    data class ScopeInfo(
        val range: TextRange,
        val color: Color
    )

    data class CollectResult(
        val descriptors: List<IndentGuideDescriptor>,
        val lineInfos: List<IndentLineInfo>,
        val scopeInfos: List<ScopeInfo>,
        val stamp: Long = -1L
    )

    companion object {
        private val INDENT_HIGHLIGHTERS_KEY =
            Key.create<MutableList<RangeHighlighter>>("BETTER_BRACKETS_GO_INDENT_HIGHLIGHTERS_KEY")
        private val LAST_TIME_INDENTS_BUILT =
            Key.create<Long>("BETTER_BRACKETS_GO_LAST_TIME_INDENTS_BUILT")
        private val KEY_CARET_LISTENER_ATTACHED =
            Key.create<Boolean>("BETTER_BRACKETS_GO_CARET_LISTENER_ATTACHED")

        val SCOPE_INFOS_KEY: Key<List<ScopeInfo>> =
            Key.create("BETTER_BRACKETS_GO_SCOPE_INFOS_KEY")
        val KEY_ACTIVE_SCOPE_HIGHLIGHTER: Key<RangeHighlighter> =
            Key.create("BETTER_BRACKETS_GO_ACTIVE_SCOPE_HIGHLIGHTER")
        val KEY_ACTIVE_SCOPE_RANGE: Key<TextRange> =
            Key.create("BETTER_BRACKETS_GO_ACTIVE_SCOPE_RANGE")

        fun getState(editor: Editor): BetterBracketsState {
            return editor.getUserData(BracketPreviewEditor.STATE_PROVIDER_KEY)?.invoke() ?: BetterBracketsState.instance
        }

        /**
         * 供预览编辑器直接调用
         */
        fun applyForPreview(
            editor: Editor,
            psiFile: PsiFile,
            state: BetterBracketsState = getState(editor)
        ) {
            val editorEx = editor as? EditorEx ?: return
            editorEx.putUserData(LAST_TIME_INDENTS_BUILT, null)
            val result = collectInformation(editorEx, psiFile, null, state)
            applyInformationToEditor(editorEx, result)
        }

        fun collectInformation(
            editor: EditorEx,
            psiFile: PsiFile,
            progress: ProgressIndicator? = null,
            state: BetterBracketsState = getState(editor),
            stamp: Long = nowStamp(editor)
        ): CollectResult {
            val isIndentEnabled = state.isGoEnabled && state.isGoIndentGuideEnabled
            val isScopeEnabled = state.isGoEnabled && state.isGoScopeEnabled

            if (!isIndentEnabled && !isScopeEnabled) {
                return CollectResult(emptyList(), emptyList(), emptyList(), stamp)
            }

            val colors = state.goCurlyColors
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

                    val curlyPairs = GoBraceSupport.findDirectCurlyPairs(element)
                    for ((lBrace, rBrace) in curlyPairs) {
                        val startOffset = lBrace.textRange.startOffset
                        val endOffset = rBrace.textRange.endOffset
                        if (startOffset !in 0..<endOffset || endOffset > document.textLength) {
                            continue
                        }

                        val startLine = document.getLineNumber(startOffset)
                        val endLine = document.getLineNumber(rBrace.textRange.startOffset)
                        val depth = GoBraceSupport.calculateAstDepth(lBrace)
                        val color = getColorForDepth(depth, colors)

                        if (isScopeEnabled) {
                            val range = TextRange(startOffset, endOffset)
                            if (seenScopes.add(Pair(range.startOffset, range.endOffset))) {
                                scopeInfos.add(ScopeInfo(range, color))
                            }
                        }

                        if (isIndentEnabled && startLine + 1 < endLine) {
                            val declarationLine = findDeclarationLine(element, lBrace, document)
                            val hostIndent = getLineIndentColumn(document, declarationLine, tabSize)
                            val lBraceIndent = getLineIndentColumn(document, startLine, tabSize)
                            val indentColumn = minOf(hostIndent, lBraceIndent)
                            val rBraceIndent = getLineIndentColumn(document, endLine, tabSize)
                            val effectiveEndLine = if (rBraceIndent > indentColumn) {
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

            return CollectResult(descriptors, lineInfos, scopeInfos, stamp)
        }

        fun applyInformationToEditor(
            editor: EditorEx,
            result: CollectResult
        ) {
            val currentStamp = nowStamp(editor)
            val stamp = editor.getUserData(LAST_TIME_INDENTS_BUILT)

            if (stamp == currentStamp && stamp == result.stamp) return
            editor.putUserData(LAST_TIME_INDENTS_BUILT, result.stamp)

            val oldHighlighters = editor.getUserData(INDENT_HIGHLIGHTERS_KEY)
            if (currentStamp == -1L) {
                if (oldHighlighters != null) {
                    for (h in oldHighlighters) {
                        h.dispose()
                    }
                    oldHighlighters.clear()
                }
                editor.putUserData(IndentGuideRenderer.INDENT_DESCRIPTORS_KEY, emptyList())
                editor.putUserData(IndentGuideRenderer.KEY_ACTIVE_INDENT_GUIDE, null)
                editor.putUserData(SCOPE_INFOS_KEY, emptyList())
                updateScopeHighlight(editor)
                return
            }

            val newHighlighters = ArrayList<RangeHighlighter>()
            val mm = editor.markupModel
            val lineInfos = result.lineInfos
            var curRange = 0

            if (oldHighlighters != null) {
                oldHighlighters.sortWith(
                    Comparator.comparing { h: RangeHighlighter -> !h.isValid }
                        .thenComparing(Segment.BY_START_OFFSET_THEN_END_OFFSET)
                )

                var curHighlight = 0
                while (curRange < lineInfos.size && curHighlight < oldHighlighters.size) {
                    val lineInfo = lineInfos[curRange]
                    val highlighter = oldHighlighters[curHighlight]
                    if (!highlighter.isValid) break

                    val cmp = compare(lineInfo.range, highlighter)
                    when {
                        cmp < 0 -> {
                            newHighlighters.add(createHighlighter(mm, lineInfo))
                            curRange++
                        }
                        cmp > 0 -> {
                            highlighter.dispose()
                            curHighlight++
                        }
                        else -> {
                            highlighter.customRenderer = GoIndentGuideRenderer(
                                lineInfo.color,
                                lineInfo.descriptor.indentLevel,
                                lineInfo.descriptor.startLine,
                                lineInfo.descriptor.endLine
                            )
                            newHighlighters.add(highlighter)
                            curHighlight++
                            curRange++
                        }
                    }
                }

                while (curHighlight < oldHighlighters.size) {
                    val highlighter = oldHighlighters[curHighlight]
                    if (!highlighter.isValid) break
                    highlighter.dispose()
                    curHighlight++
                }
            }

            val startRangeIndex = curRange
            DocumentUtil.executeInBulk(editor.document, lineInfos.size > 10000) {
                for (i in startRangeIndex until lineInfos.size) {
                    newHighlighters.add(createHighlighter(mm, lineInfos[i]))
                }
            }

            editor.putUserData(INDENT_HIGHLIGHTERS_KEY, newHighlighters)
            editor.putUserData(IndentGuideRenderer.INDENT_DESCRIPTORS_KEY, result.descriptors)
            editor.indentsModel.assumeIndents(result.descriptors)

            val initialGuide = IndentGuideRenderer.findActiveGuide(editor)
            editor.putUserData(IndentGuideRenderer.KEY_ACTIVE_INDENT_GUIDE, initialGuide)

            editor.putUserData(SCOPE_INFOS_KEY, result.scopeInfos)
            updateScopeHighlight(editor)

            ensureCaretListenerAttached(editor)
        }

        private fun createHighlighter(mm: MarkupModel, lineInfo: IndentLineInfo): RangeHighlighter {
            val highlighter = mm.addRangeHighlighter(
                lineInfo.range.startOffset,
                lineInfo.range.endOffset,
                0,
                null,
                HighlighterTargetArea.EXACT_RANGE
            )
            highlighter.customRenderer = GoIndentGuideRenderer(
                lineInfo.color,
                lineInfo.descriptor.indentLevel,
                lineInfo.descriptor.startLine,
                lineInfo.descriptor.endLine
            )
            return highlighter
        }

        private fun findDeclarationLine(element: PsiElement, lBrace: PsiElement, document: Document): Int {
            val lBraceLine = document.getLineNumber(lBrace.textRange.startOffset)
            val elementType = element.node?.elementType?.toString() ?: ""
            val host = when {
                elementType.endsWith("BLOCK") -> {
                    val parent = element.parent
                    val parentType = parent?.node?.elementType?.toString() ?: ""
                    when {
                        parentType.endsWith("FUNCTION_DECLARATION") ||
                            parentType.endsWith("METHOD_DECLARATION") ||
                            parentType.endsWith("IF_STATEMENT") ||
                            parentType.endsWith("ELSE_STATEMENT") ||
                            parentType.endsWith("FOR_STATEMENT") ||
                            parentType.endsWith("FUNCTION_LIT") -> parent!!
                        else -> element
                    }
                }
                elementType.endsWith("LITERAL_VALUE") -> {
                    val parent = element.parent
                    val parentType = parent?.node?.elementType?.toString() ?: ""
                    if (parentType.endsWith("COMPOSITE_LIT")) parent!! else element
                }
                else -> element
            }
            val hostStartOffset = host.textRange?.startOffset ?: return lBraceLine
            val hostLine = document.getLineNumber(hostStartOffset.coerceIn(0, document.textLength))
            return minOf(hostLine, lBraceLine)
        }

        private fun getColorForDepth(depth: Int, colors: List<String>): Color {
            return if (colors.isNotEmpty()) {
                val hex = colors[if (depth >= 0) depth % colors.size else 0]
                ColorCalculator.parseHexColor(hex)
            } else {
                Color(0x3F, 0x91, 0x01)
            }
        }

        private fun getLineIndentColumn(document: Document, line: Int, tabSize: Int): Int {
            if (line !in 0 until document.lineCount) return 0
            val start = document.getLineStartOffset(line)
            val end = document.getLineEndOffset(line)
            val chars = document.charsSequence
            var column = 0
            var offset = start
            while (offset < end) {
                val c = chars[offset]
                when (c) {
                    ' ' -> column++
                    '\t' -> column = (column / tabSize + 1) * tabSize
                    else -> break
                }
                offset++
            }
            return column
        }

        private fun nowStamp(editor: EditorEx): Long {
            val state = getState(editor)
            val isIndentEnabled = state.isGoEnabled && state.isGoIndentGuideEnabled
            val isScopeEnabled = state.isGoEnabled && state.isGoScopeEnabled

            return if (isIndentEnabled || isScopeEnabled) {
                val colorHash = state.goCurlyColors.hashCode().toLong()
                val flags = (if (isIndentEnabled) 1L else 0L) or
                    (if (isScopeEnabled) 2L else 0L)
                editor.document.modificationStamp xor (EditorUtil.getTabSize(editor).toLong() shl 24) xor (colorHash shl 32) xor (flags shl 48)
            } else {
                -1L
            }
        }

        private fun compareRanges(r1: TextRange, r2: TextRange): Int {
            val answer = r1.startOffset - r2.startOffset
            return if (answer != 0) answer else r1.endOffset - r2.endOffset
        }

        private fun compare(r: TextRange, h: RangeHighlighter): Int {
            val answer = r.startOffset - h.startOffset
            return if (answer != 0) answer else r.endOffset - h.endOffset
        }

        fun updateScopeHighlight(editor: Editor) {
            val state = getState(editor)
            val oldHighlighter = editor.getUserData(KEY_ACTIVE_SCOPE_HIGHLIGHTER)

            if (!state.isGoEnabled || !state.isGoScopeEnabled) {
                if (oldHighlighter != null) {
                    oldHighlighter.dispose()
                    editor.putUserData(KEY_ACTIVE_SCOPE_HIGHLIGHTER, null)
                    editor.putUserData(KEY_ACTIVE_SCOPE_RANGE, null)
                }
                return
            }

            val scopeInfos = editor.getUserData(SCOPE_INFOS_KEY) ?: emptyList()
            val caretOffset = editor.caretModel.offset

            val activeScope = scopeInfos
                .filter { caretOffset in it.range.startOffset..it.range.endOffset }
                .minByOrNull { it.range.length }

            val lastRange = editor.getUserData(KEY_ACTIVE_SCOPE_RANGE)
            val newRange = activeScope?.range

            if (newRange != lastRange || oldHighlighter == null || !oldHighlighter.isValid) {
                oldHighlighter?.dispose()
                editor.putUserData(KEY_ACTIVE_SCOPE_RANGE, newRange)

                if (activeScope != null && activeScope.range.endOffset <= editor.document.textLength) {
                    val attributes = TextAttributes().apply {
                        effectType = EffectType.ROUNDED_BOX
                        effectColor = activeScope.color
                    }
                    val newHighlighter = editor.markupModel.addRangeHighlighter(
                        activeScope.range.startOffset,
                        activeScope.range.endOffset,
                        HighlighterLayer.ELEMENT_UNDER_CARET,
                        attributes,
                        HighlighterTargetArea.EXACT_RANGE
                    )
                    editor.putUserData(KEY_ACTIVE_SCOPE_HIGHLIGHTER, newHighlighter)
                } else {
                    editor.putUserData(KEY_ACTIVE_SCOPE_HIGHLIGHTER, null)
                }
            }
        }

        fun ensureCaretListenerAttached(editor: Editor) {
            if (editor.getUserData(KEY_CARET_LISTENER_ATTACHED) == true) return
            editor.putUserData(KEY_CARET_LISTENER_ATTACHED, true)

            val listener = object : CaretListener {
                override fun caretPositionChanged(e: CaretEvent) {
                    val state = getState(editor)

                    if (state.isGoEnabled && state.isGoIndentGuideEnabled) {
                        val currentGuide = IndentGuideRenderer.findActiveGuide(editor)
                        val lastGuide = editor.getUserData(IndentGuideRenderer.KEY_ACTIVE_INDENT_GUIDE)
                        if (currentGuide != lastGuide) {
                            editor.putUserData(IndentGuideRenderer.KEY_ACTIVE_INDENT_GUIDE, currentGuide)
                            editor.contentComponent.repaint()
                        }
                    }

                    if (state.isGoEnabled && state.isGoScopeEnabled) {
                        updateScopeHighlight(editor)
                    }
                }
            }

            if (editor is Disposable) {
                editor.caretModel.addCaretListener(listener, editor)
            } else {
                editor.caretModel.addCaretListener(listener)
            }
        }
    }

    /**
     * Go 缩进引导线渲染器（支持显式起止行号、末行渲染及行缩进有效性检查）。
     */
    private class GoIndentGuideRenderer(
        val color: Color,
        val indentColumn: Int,
        val targetStartLine: Int,
        val targetEndLine: Int
    ) : CustomHighlighterRenderer {

        override fun paint(editor: Editor, highlighter: RangeHighlighter, g: Graphics) {
            if (editor !is EditorEx) return

            val doc = highlighter.document
            val startOffset = highlighter.startOffset
            if (doc.lineCount == 0 || startOffset >= doc.textLength) return

            val startLine = targetStartLine
            val endLine = targetEndLine
            if (startLine < 0 || startLine + 1 >= endLine || startLine + 1 >= doc.lineCount) return

            val lineHeight = editor.lineHeight

            val startVisualPos = editor.logicalToVisualPosition(LogicalPosition(startLine + 1, indentColumn))
            val pointX = editor.visualPositionToXY(startVisualPos).x
            val targetX = max(0, pointX + getIndentGuideShift(editor))

            val startY = editor.visualPositionToXY(startVisualPos).y
            var maxY = if (endLine >= doc.lineCount) {
                val lastLinePos = editor.logicalToVisualPosition(LogicalPosition(doc.lineCount - 1, indentColumn))
                editor.visualPositionToXY(lastLinePos).y + lineHeight
            } else {
                val endVisualPos = editor.logicalToVisualPosition(LogicalPosition(endLine, indentColumn))
                editor.visualPositionToXY(endVisualPos).y
            }

            val clip = g.clipBounds
            if (clip != null) {
                if (clip.y >= maxY || clip.y + clip.height <= startY) {
                    return
                }
                maxY = min(maxY, clip.y + clip.height)
            }
            if (startY >= maxY) return

            val guide = editor.getUserData(IndentGuideRenderer.KEY_ACTIVE_INDENT_GUIDE)
                ?: IndentGuideRenderer.findActiveGuide(editor)
            val selected = guide != null &&
                guide.indentLevel == indentColumn &&
                guide.startLine == startLine &&
                guide.endLine == endLine

            val g2d = g as? Graphics2D ?: return
            val oldColor = g2d.color
            try {
                g2d.color = color

                val tabSize = EditorUtil.getTabSize(editor).coerceAtLeast(1)
                val softWraps = editor.softWrapModel.registeredSoftWraps

                val drawSegment = { segStart: Int, segEnd: Int ->
                    val segStartVisual = editor.logicalToVisualPosition(LogicalPosition(segStart, indentColumn))
                    val segStartY = editor.visualPositionToXY(segStartVisual).y
                    var segMaxY = if (segEnd + 1 >= doc.lineCount) {
                        val lastLinePos = editor.logicalToVisualPosition(LogicalPosition(doc.lineCount - 1, indentColumn))
                        editor.visualPositionToXY(lastLinePos).y + lineHeight
                    } else {
                        val segEndVisual = editor.logicalToVisualPosition(LogicalPosition(segEnd + 1, indentColumn))
                        editor.visualPositionToXY(segEndVisual).y
                    }

                    var paintAllowed = true
                    if (clip != null) {
                        if (clip.y >= segMaxY || clip.y + clip.height <= segStartY) {
                            paintAllowed = false
                        } else {
                            segMaxY = min(segMaxY, clip.y + clip.height)
                        }
                    }
                    if (paintAllowed && segStartY < segMaxY) {
                        val actualStartY = if (clip != null && segStartY < clip.y) clip.y else segStartY
                        if (actualStartY < segMaxY) {
                            if (selected) {
                                LinePainter2D.paint(g2d, targetX.toDouble(), actualStartY.toDouble(), targetX.toDouble(), (segMaxY - 1).toDouble())
                                LinePainter2D.paint(g2d, (targetX + 1).toDouble(), actualStartY.toDouble(), (targetX + 1).toDouble(), (segMaxY - 1).toDouble())
                            } else {
                                LinePainter2D.paint(g2d, targetX.toDouble(), actualStartY.toDouble(), targetX.toDouble(), (segMaxY - 1).toDouble())
                            }
                        }
                    }
                }

                if (softWraps.isEmpty()) {
                    val effectiveRenderEndLine = minOf(endLine, doc.lineCount)
                    var segStartLine = -1
                    for (line in (startLine + 1) until effectiveRenderEndLine) {
                        if (isLineValidForIndentGuide(doc, line, indentColumn, tabSize)) {
                            if (segStartLine == -1) {
                                segStartLine = line
                            }
                        } else {
                            if (segStartLine != -1) {
                                drawSegment(segStartLine, line - 1)
                                segStartLine = -1
                            }
                        }
                    }
                    if (segStartLine != -1) {
                        drawSegment(segStartLine, effectiveRenderEndLine - 1)
                    }
                } else {
                    var curY = startY
                    var startVisualLine = startVisualPos.line
                    if (clip != null && curY < clip.y) {
                        curY = clip.y
                        startVisualLine = editor.yToVisualLine(clip.y)
                    }
                    val it = VisualLinesIterator(editor as EditorImpl, startVisualLine)
                    while (!it.atEnd()) {
                        val lineY = it.y
                        if (lineY >= curY) {
                            if (lineY >= maxY) break
                            val logLine = editor.visualToLogicalPosition(VisualPosition(it.visualLine, 0)).line
                            val isLogicalLineValid = isLineValidForIndentGuide(doc, logLine, indentColumn, tabSize)
                            if (!isLogicalLineValid) {
                                if (curY < lineY) {
                                    if (selected) {
                                        LinePainter2D.paint(g2d, targetX.toDouble(), curY.toDouble(), targetX.toDouble(), (lineY - 1).toDouble())
                                        LinePainter2D.paint(g2d, (targetX + 1).toDouble(), curY.toDouble(), (targetX + 1).toDouble(), (lineY - 1).toDouble())
                                    } else {
                                        LinePainter2D.paint(g2d, targetX.toDouble(), curY.toDouble(), targetX.toDouble(), (lineY - 1).toDouble())
                                    }
                                }
                                curY = lineY + lineHeight
                            } else if (it.startsWithSoftWrap()) {
                                val softWrap: SoftWrap = softWraps[it.startOrPrevWrapIndex]
                                if (softWrap.indentInColumns < indentColumn) {
                                    if (curY < lineY) {
                                        if (selected) {
                                            LinePainter2D.paint(g2d, targetX.toDouble(), curY.toDouble(), targetX.toDouble(), (lineY - 1).toDouble())
                                            LinePainter2D.paint(g2d, (targetX + 1).toDouble(), curY.toDouble(), (targetX + 1).toDouble(), (lineY - 1).toDouble())
                                        } else {
                                            LinePainter2D.paint(g2d, targetX.toDouble(), curY.toDouble(), targetX.toDouble(), (lineY - 1).toDouble())
                                        }
                                    }
                                    curY = lineY + lineHeight
                                }
                            }
                        }
                        it.advance()
                    }
                    if (curY < maxY) {
                        if (selected) {
                            LinePainter2D.paint(g2d, targetX.toDouble(), curY.toDouble(), targetX.toDouble(), (maxY - 1).toDouble())
                            LinePainter2D.paint(g2d, (targetX + 1).toDouble(), curY.toDouble(), (targetX + 1).toDouble(), (maxY - 1).toDouble())
                        } else {
                            LinePainter2D.paint(g2d, targetX.toDouble(), curY.toDouble(), targetX.toDouble(), (maxY - 1).toDouble())
                        }
                    }
                }
            } finally {
                g2d.color = oldColor
            }
        }

        private fun isLineValidForIndentGuide(doc: Document, line: Int, indentColumn: Int, tabSize: Int): Boolean {
            if (line !in 0 until doc.lineCount) return false
            val start = doc.getLineStartOffset(line)
            val end = doc.getLineEndOffset(line)
            val chars = doc.charsSequence
            var col = 0
            var offset = start
            while (offset < end) {
                val c = chars[offset]
                when (c) {
                    ' ' -> col++
                    '\t' -> col = (col / tabSize + 1) * tabSize
                    '\r', '\n' -> break
                    else -> {
                        return col > indentColumn
                    }
                }
                offset++
            }
            return true
        }

        private fun getIndentGuideShift(editor: EditorEx): Int {
            return try {
                EditorPainter.getIndentGuideShift(editor)
            } catch (_: Throwable) {
                0
            }
        }
    }
}
