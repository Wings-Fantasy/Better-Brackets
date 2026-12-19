package com.hxshijie.betterBrackets.core

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.ProblemHighlightFilter
import com.intellij.psi.PsiFile
import com.intellij.psi.SingleRootFileViewProvider

/**
 * 文件工具类，用于接入 JetBrains IDE 的大文件高亮保护及高亮可用性检查。
 */
object BetterBracketsFileUtil {

    fun isHighlightingAllowed(file: PsiFile): Boolean {
        if (!file.isValid) {
            return false
        }

        val virtualFile = file.virtualFile
        if (virtualFile != null) {
            if (SingleRootFileViewProvider.isTooLargeForIntelligence(virtualFile) ||
                SingleRootFileViewProvider.isTooLargeForContentLoading(virtualFile)
            ) {
                return false
            }
        }

        if (!ProblemHighlightFilter.shouldHighlightFile(file)) {
            return false
        }

        val project = file.project
        if (!project.isDisposed && !DaemonCodeAnalyzer.getInstance(project).isHighlightingAvailable(file)) {
            return false
        }

        return true
    }

    /**
     * 判断文件是否为 Vue 单文件组件（仅依赖平台 PSI 基础属性，避免核心模块反向依赖 Vue/JS/CSS 可选插件）。
     */
    fun isVueFile(file: PsiFile): Boolean {
        return file.javaClass.name == "org.jetbrains.vuejs.lang.html.VueFile" ||
            file.name.endsWith(".vue", ignoreCase = true) ||
            file.fileType.name.equals("Vue", ignoreCase = true) ||
            file.fileType.defaultExtension.equals("vue", ignoreCase = true)
    }
}
