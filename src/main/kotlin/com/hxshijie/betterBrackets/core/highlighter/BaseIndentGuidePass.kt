package com.hxshijie.betterBrackets.core.highlighter

import com.hxshijie.betterBrackets.core.ColorCalculator
import com.hxshijie.betterBrackets.settings.BetterBracketsState
import com.hxshijie.betterBrackets.settings.configurable.ui.BracketPreviewEditor
import com.intellij.codeHighlighting.TextEditorHighlightingPass
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.IndentGuideDescriptor
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.util.EditorUtil
import com.intellij.openapi.editor.markup.EffectType
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.MarkupModel
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.Segment
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile
import com.intellij.util.DocumentUtil
import java.awt.Color
import kotlin.collections.ArrayList

/**
 * 缩进引导线与作用域高亮 Pass 的语言无关策略接口。
 */
interface IndentGuidePassSpec {
    val useExplicitLineRange: Boolean get() = false
    val checkLineIndent: Boolean get() = true
    val sortScopeByActiveLength: Boolean get() = true

    fun isIndentGuideEnabled(state: BetterBracketsState): Boolean
    fun isScopeEnabled(state: BetterBracketsState): Boolean
    fun computeStamp(editor: EditorEx, state: BetterBracketsState): Long

    fun collectInformation(
        editor: EditorEx,
        psiFile: PsiFile,
        progress: ProgressIndicator?,
        state: BetterBracketsState,
        stamp: Long
    ): BaseIndentGuidePass.CollectResult
}

/**
 * 各语言缩进引导线与作用域高亮 Pass 的公共基类，统一管理 RangeHighlighter、作用域框、光标监听与预览刷新。
 */
abstract class BaseIndentGuidePass(
    project: Project,
    editor: Editor,
    protected val psiFile: PsiFile
) : TextEditorHighlightingPass(project, editor.document, false), DumbAware {

    protected val myEditor: EditorEx? = editor as? EditorEx

    @Volatile
    private var myResult: CollectResult? = null

    protected abstract val spec: IndentGuidePassSpec

    override fun doCollectInformation(progress: ProgressIndicator) {
        val editorEx = myEditor ?: return
        val state = getState(editorEx)
        val currentStamp = spec.computeStamp(editorEx, state)
        val stamp = editorEx.getUserData(LAST_TIME_INDENTS_BUILT)
        if (stamp != null && stamp == currentStamp) return

        myResult = spec.collectInformation(editorEx, psiFile, progress, state, currentStamp)
    }

    override fun doApplyInformationToEditor() {
        val editorEx = myEditor ?: return
        val result = myResult ?: return
        applyInformationToEditor(editorEx, result, spec)
    }

    data class IndentLineInfo(
        val range: TextRange,
        val descriptor: IndentGuideDescriptor,
        val color: Color
    )

    data class ScopeInfo(
        val activeRange: TextRange,
        val highlightRange: TextRange,
        val color: Color
    ) {
        constructor(range: TextRange, color: Color) : this(range, range, color)
    }

    data class TagHighlightInfo(
        val range: TextRange,
        val color: Color
    )

    data class CollectResult(
        val descriptors: List<IndentGuideDescriptor>,
        val lineInfos: List<IndentLineInfo>,
        val scopeInfos: List<ScopeInfo>,
        val tagHighlightInfos: List<TagHighlightInfo> = emptyList(),
        val stamp: Long = -1L
    )

    companion object {
        private val DEFAULT_COLOR = Color(0x3F, 0x91, 0x01)

        private val INDENT_HIGHLIGHTERS_KEY =
            Key.create<MutableList<RangeHighlighter>>("BETTER_BRACKETS_INDENT_HIGHLIGHTERS_KEY")
        private val TAG_HIGHLIGHTERS_KEY =
            Key.create<MutableList<RangeHighlighter>>("BETTER_BRACKETS_TAG_HIGHLIGHTERS_KEY")
        private val TAG_COLOR_KEY =
            Key.create<Color>("BETTER_BRACKETS_TAG_COLOR_KEY")
        private val LAST_TIME_INDENTS_BUILT =
            Key.create<Long>("BETTER_BRACKETS_LAST_TIME_INDENTS_BUILT")
        private val KEY_CARET_LISTENER_ATTACHED =
            Key.create<Boolean>("BETTER_BRACKETS_CARET_LISTENER_ATTACHED")
        private val ACTIVE_SPEC_KEY =
            Key.create<IndentGuidePassSpec>("BETTER_BRACKETS_ACTIVE_PASS_SPEC")

        private val SCOPE_INFOS_KEY: Key<List<ScopeInfo>> =
            Key.create("BETTER_BRACKETS_SCOPE_INFOS_KEY")
        private val KEY_ACTIVE_SCOPE_HIGHLIGHTER: Key<RangeHighlighter> =
            Key.create("BETTER_BRACKETS_ACTIVE_SCOPE_HIGHLIGHTER")
        private val KEY_ACTIVE_SCOPE_RANGE: Key<TextRange> =
            Key.create("BETTER_BRACKETS_ACTIVE_SCOPE_RANGE")

        fun getState(editor: Editor?): BetterBracketsState {
            return editor?.getUserData(BracketPreviewEditor.STATE_PROVIDER_KEY)?.invoke() ?: BetterBracketsState.instance
        }

        /**
         * 供设置页面预览编辑器在 EDT 中直接计算与渲染缩进引导线和作用域高亮（不实例化 TextEditorHighlightingPass）。
         */
        fun applyForPreview(
            editor: Editor,
            psiFile: PsiFile,
            spec: IndentGuidePassSpec,
            state: BetterBracketsState = getState(editor)
        ) {
            val editorEx = editor as? EditorEx ?: return
            editorEx.putUserData(LAST_TIME_INDENTS_BUILT, null)
            val stamp = spec.computeStamp(editorEx, state)
            val result = spec.collectInformation(editorEx, psiFile, null, state, stamp)
            applyInformationToEditor(editorEx, result, spec, state)
        }

        fun buildStamp(
            editor: EditorEx,
            colorHash64: Long,
            flags: Long
        ): Long {
            return editor.document.modificationStamp xor
                (EditorUtil.getTabSize(editor).toLong() shl 24) xor
                colorHash64 xor
                (flags shl 48)
        }

        fun getColorForDepth(depth: Int, colors: List<String>): Color {
            return if (colors.isNotEmpty()) {
                val hex = colors[if (depth >= 0) depth % colors.size else 0]
                ColorCalculator.parseHexColor(hex)
            } else {
                DEFAULT_COLOR
            }
        }

        fun getLineIndentColumn(document: Document, line: Int, tabSize: Int): Int {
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

        fun trimTrailingWhitespace(document: Document, start: Int, end: Int): Int {
            val chars = document.charsSequence
            var current = minOf(end, chars.length)
            while (current > start && chars[current - 1].isWhitespace()) {
                current--
            }
            return current
        }

        fun compareRanges(r1: TextRange, r2: TextRange): Int {
            val answer = r1.startOffset - r2.startOffset
            return if (answer != 0) answer else r1.endOffset - r2.endOffset
        }

        private fun compare(r: TextRange, h: RangeHighlighter): Int {
            val answer = r.startOffset - h.startOffset
            return if (answer != 0) answer else r.endOffset - h.endOffset
        }

        fun applyInformationToEditor(
            editor: EditorEx,
            result: CollectResult,
            spec: IndentGuidePassSpec,
            state: BetterBracketsState = getState(editor)
        ) {
            val currentStamp = spec.computeStamp(editor, state)
            val stamp = editor.getUserData(LAST_TIME_INDENTS_BUILT)

            if (stamp == currentStamp && stamp == result.stamp) return
            editor.putUserData(LAST_TIME_INDENTS_BUILT, result.stamp)
            editor.putUserData(ACTIVE_SPEC_KEY, spec)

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
                updateScopeHighlight(editor, spec, state)
                updateTagHighlighters(editor, emptyList(), isClearOnly = true)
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
                            newHighlighters.add(createHighlighter(mm, lineInfo, spec))
                            curRange++
                        }
                        cmp > 0 -> {
                            highlighter.dispose()
                            curHighlight++
                        }
                        else -> {
                            highlighter.customRenderer = createIndentGuideRenderer(lineInfo, spec)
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
                    newHighlighters.add(createHighlighter(mm, lineInfos[i], spec))
                }
            }

            editor.putUserData(INDENT_HIGHLIGHTERS_KEY, newHighlighters)
            editor.putUserData(IndentGuideRenderer.INDENT_DESCRIPTORS_KEY, result.descriptors)
            editor.indentsModel.assumeIndents(result.descriptors)

            val initialGuide = IndentGuideRenderer.findActiveGuide(editor)
            editor.putUserData(IndentGuideRenderer.KEY_ACTIVE_INDENT_GUIDE, initialGuide)

            editor.putUserData(SCOPE_INFOS_KEY, result.scopeInfos)
            updateScopeHighlight(editor, spec, state)
            updateTagHighlighters(editor, result.tagHighlightInfos, isClearOnly = result.tagHighlightInfos.isEmpty())

            ensureCaretListenerAttached(editor)
        }

        private fun createIndentGuideRenderer(
            lineInfo: IndentLineInfo,
            spec: IndentGuidePassSpec
        ): IndentGuideRenderer {
            return if (spec.useExplicitLineRange) {
                IndentGuideRenderer(
                    lineInfo.color,
                    lineInfo.descriptor.indentLevel,
                    lineInfo.descriptor.startLine,
                    lineInfo.descriptor.endLine,
                    spec.checkLineIndent
                )
            } else {
                IndentGuideRenderer(
                    lineInfo.color,
                    lineInfo.descriptor.indentLevel,
                    checkLineIndent = spec.checkLineIndent
                )
            }
        }

        private fun createHighlighter(
            mm: MarkupModel,
            lineInfo: IndentLineInfo,
            spec: IndentGuidePassSpec
        ): RangeHighlighter {
            val highlighter = mm.addRangeHighlighter(
                lineInfo.range.startOffset,
                lineInfo.range.endOffset,
                0,
                null,
                HighlighterTargetArea.EXACT_RANGE
            )
            highlighter.customRenderer = createIndentGuideRenderer(lineInfo, spec)
            return highlighter
        }

        private fun updateTagHighlighters(
            editor: EditorEx,
            tagHighlightInfos: List<TagHighlightInfo>,
            isClearOnly: Boolean
        ) {
            val oldHighlighters = editor.getUserData(TAG_HIGHLIGHTERS_KEY)
            if (isClearOnly || tagHighlightInfos.isEmpty()) {
                if (oldHighlighters != null) {
                    oldHighlighters.forEach { it.dispose() }
                    oldHighlighters.clear()
                    editor.putUserData(TAG_HIGHLIGHTERS_KEY, null)
                }
                return
            }

            val mm = editor.markupModel
            val newHighlighters = ArrayList<RangeHighlighter>(tagHighlightInfos.size)
            var curRange = 0

            if (oldHighlighters != null) {
                oldHighlighters.sortWith(
                    Comparator.comparing { h: RangeHighlighter -> !h.isValid }
                        .thenComparing(Segment.BY_START_OFFSET_THEN_END_OFFSET)
                )

                var curHighlight = 0
                while (curRange < tagHighlightInfos.size && curHighlight < oldHighlighters.size) {
                    val tagInfo = tagHighlightInfos[curRange]
                    val highlighter = oldHighlighters[curHighlight]
                    if (!highlighter.isValid) break

                    val cmp = compare(tagInfo.range, highlighter)
                    when {
                        cmp < 0 -> {
                            newHighlighters.add(createTagHighlighter(mm, tagInfo))
                            curRange++
                        }
                        cmp > 0 -> {
                            highlighter.dispose()
                            curHighlight++
                        }
                        else -> {
                            val oldColor = highlighter.getUserData(TAG_COLOR_KEY)
                            if (oldColor != tagInfo.color) {
                                highlighter.dispose()
                                newHighlighters.add(createTagHighlighter(mm, tagInfo))
                            } else {
                                newHighlighters.add(highlighter)
                            }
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
            DocumentUtil.executeInBulk(editor.document, tagHighlightInfos.size > 1000) {
                for (i in startRangeIndex until tagHighlightInfos.size) {
                    newHighlighters.add(createTagHighlighter(mm, tagHighlightInfos[i]))
                }
            }

            editor.putUserData(TAG_HIGHLIGHTERS_KEY, newHighlighters)
        }

        private fun createTagHighlighter(mm: MarkupModel, tagInfo: TagHighlightInfo): RangeHighlighter {
            val attributes = TextAttributes().apply {
                foregroundColor = tagInfo.color
            }
            val highlighter = mm.addRangeHighlighter(
                tagInfo.range.startOffset,
                tagInfo.range.endOffset,
                HighlighterLayer.ADDITIONAL_SYNTAX + 100,
                attributes,
                HighlighterTargetArea.EXACT_RANGE
            )
            highlighter.putUserData(TAG_COLOR_KEY, tagInfo.color)
            return highlighter
        }

        fun updateScopeHighlight(
            editor: Editor,
            spec: IndentGuidePassSpec? = editor.getUserData(ACTIVE_SPEC_KEY),
            state: BetterBracketsState = getState(editor)
        ) {
            val oldHighlighter = editor.getUserData(KEY_ACTIVE_SCOPE_HIGHLIGHTER)

            if (spec == null || !spec.isScopeEnabled(state)) {
                if (oldHighlighter != null) {
                    oldHighlighter.dispose()
                    editor.putUserData(KEY_ACTIVE_SCOPE_HIGHLIGHTER, null)
                    editor.putUserData(KEY_ACTIVE_SCOPE_RANGE, null)
                }
                return
            }

            val scopeInfos = editor.getUserData(SCOPE_INFOS_KEY) ?: emptyList()
            val caretOffset = editor.caretModel.offset

            val candidates = scopeInfos.filter { caretOffset in it.activeRange.startOffset..it.activeRange.endOffset }
            val activeScope = if (spec.sortScopeByActiveLength) {
                candidates.minByOrNull { it.activeRange.length }
            } else {
                candidates.minByOrNull { it.highlightRange.length }
            }

            val lastRange = editor.getUserData(KEY_ACTIVE_SCOPE_RANGE)
            val newRange = activeScope?.highlightRange

            if (newRange != lastRange || oldHighlighter == null || !oldHighlighter.isValid) {
                oldHighlighter?.dispose()
                editor.putUserData(KEY_ACTIVE_SCOPE_RANGE, newRange)

                if (activeScope != null && activeScope.highlightRange.endOffset <= editor.document.textLength) {
                    val attributes = TextAttributes().apply {
                        effectType = EffectType.ROUNDED_BOX
                        effectColor = activeScope.color
                    }
                    val newHighlighter = editor.markupModel.addRangeHighlighter(
                        activeScope.highlightRange.startOffset,
                        activeScope.highlightRange.endOffset,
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

        private fun ensureCaretListenerAttached(editor: Editor) {
            if (editor.getUserData(KEY_CARET_LISTENER_ATTACHED) == true) return
            editor.putUserData(KEY_CARET_LISTENER_ATTACHED, true)

            val listener = object : CaretListener {
                override fun caretPositionChanged(e: CaretEvent) {
                    val currentSpec = editor.getUserData(ACTIVE_SPEC_KEY) ?: return
                    val state = getState(editor)

                    if (currentSpec.isIndentGuideEnabled(state)) {
                        val currentGuide = IndentGuideRenderer.findActiveGuide(editor)
                        val lastGuide = editor.getUserData(IndentGuideRenderer.KEY_ACTIVE_INDENT_GUIDE)
                        if (currentGuide != lastGuide) {
                            editor.putUserData(IndentGuideRenderer.KEY_ACTIVE_INDENT_GUIDE, currentGuide)
                            editor.contentComponent.repaint()
                        }
                    }

                    if (currentSpec.isScopeEnabled(state) || editor.getUserData(KEY_ACTIVE_SCOPE_HIGHLIGHTER) != null) {
                        updateScopeHighlight(editor, currentSpec, state)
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
}
