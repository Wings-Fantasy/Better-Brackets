package com.hxshijie.betterBrackets.support.sql

import com.hxshijie.betterBrackets.core.BetterBracketsFileUtil
import com.intellij.codeHighlighting.*
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile

/**
 * SQL 语言代码分析高亮 Pass 工厂。
 */
class SqlIndentGuidePassFactory :
    TextEditorHighlightingPassFactoryRegistrar,
    TextEditorHighlightingPassFactory,
    DumbAware {

    override fun createHighlightingPass(file: PsiFile, editor: Editor): TextEditorHighlightingPass? {
        if (editor !is EditorEx) return null
        if (!BetterBracketsFileUtil.isHighlightingAllowed(file)) return null
        if (!SqlBraceSupport.isSqlFile(file)) return null
        if (file.textLength != editor.document.textLength) return null
        return SqlIndentGuidePass(file.project, editor, file)
    }

    override fun registerHighlightingPassFactory(
        registrar: TextEditorHighlightingPassRegistrar,
        project: Project
    ) {
        registrar.registerTextEditorHighlightingPass(
            this,
            TextEditorHighlightingPassRegistrar.Anchor.AFTER,
            Pass.UPDATE_ALL,
            false,
            false
        )
    }
}
