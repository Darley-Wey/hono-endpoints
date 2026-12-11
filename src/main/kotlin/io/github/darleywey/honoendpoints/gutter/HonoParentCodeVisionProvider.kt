package io.github.darleywey.honoendpoints.gutter

import com.intellij.codeInsight.codeVision.CodeVisionAnchorKind
import com.intellij.codeInsight.codeVision.CodeVisionEntry
import com.intellij.codeInsight.codeVision.CodeVisionRelativeOrdering
import com.intellij.codeInsight.codeVision.settings.CodeVisionGroupSettingProvider
import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.codeInsight.hints.codeVision.DaemonBoundCodeVisionProvider
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSNewExpression
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.util.PsiTreeUtil
import io.github.darleywey.honoendpoints.HonoBundle.message
import io.github.darleywey.honoendpoints.analysis.HonoProjectScanner
import io.github.darleywey.honoendpoints.analysis.HonoRouterResolver
import io.github.darleywey.honoendpoints.framework.HonoFrameworkDetector
import io.github.darleywey.honoendpoints.model.HonoRouter
import io.github.darleywey.honoendpoints.project.HonoProjectModel

private const val PARENT_CONTEXT_ID = "hono.parent.context"

class HonoParentCodeVisionProvider : DaemonBoundCodeVisionProvider {
    override val id = PARENT_CONTEXT_ID
    override val name: String get() = message("navigation.inlay.settings")
    override val defaultAnchor = CodeVisionAnchorKind.Top
    override val relativeOrderings: List<CodeVisionRelativeOrdering> = emptyList()

    override fun computeForEditor(editor: Editor, file: PsiFile): List<Pair<TextRange, CodeVisionEntry>> {
        val project = file.project
        val virtualFile = file.virtualFile ?: return emptyList()
        if (DumbService.isDumb(project) || !HonoProjectScanner.isProjectSource(project, virtualFile) ||
            !HonoFrameworkDetector.isPresent(project)
        ) return emptyList()

        val resolver = HonoRouterResolver()
        val mounts by lazy(LazyThreadSafetyMode.NONE) { HonoProjectModel.mounts(project) }
        val hints = linkedMapOf<Pair<Int, HonoSitePaths>, Pair<TextRange, CodeVisionEntry>>()
        val occupied = mutableSetOf<Pair<Int, HonoRouter>>()
        val (constructors, registrations) = PsiTreeUtil.findChildrenOfType(file, JSCallExpression::class.java)
            .partition { it is JSNewExpression }
        for (call in registrations.asSequence() + constructors.asSequence()) {
            ProgressManager.checkCanceled()
            val site = resolver.navigationSite(call) ?: continue
            val context = mounts.pathsFor(site)
            if (context.fullPaths.isEmpty()) continue
            val range = site.anchor.textRange
            val line = editor.document.getLineNumber(range.startOffset)
            // On a one-line declaration, show its explicit paths in preference to the bare constructor.
            if (!occupied.add(line to site.view.router) && call is JSNewExpression) continue
            val source = SmartPointerManager.createPointer(call)
            hints[line to context] = range to ClickableTextCodeVisionEntry(
                context.inlayText, id,
                { _, clickedEditor -> navigateToParentContext(clickedEditor, source) },
                icon = ParentContextIcons.inlay, tooltip = message("navigation.parent"),
            )
        }
        return hints.values.toList()
    }
}

class HonoParentCodeVisionSettings : CodeVisionGroupSettingProvider {
    override val groupId = PARENT_CONTEXT_ID
    override val groupName: String get() = message("navigation.inlay.settings")
    override val description: String get() = message("navigation.inlay.description")
}
