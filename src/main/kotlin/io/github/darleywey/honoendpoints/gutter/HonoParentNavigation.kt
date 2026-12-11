package io.github.darleywey.honoendpoints.gutter

import com.intellij.codeInsight.hint.HintManager
import com.intellij.codeInsight.navigation.PsiTargetNavigator
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.IconLoader
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.util.concurrency.AppExecutorUtil
import io.github.darleywey.honoendpoints.HonoBundle.message
import io.github.darleywey.honoendpoints.analysis.HonoRouterResolver
import io.github.darleywey.honoendpoints.project.HonoProjectModel

internal object ParentContextIcons {
    val menu = IconLoader.getIcon("/icons/parentContext.svg", ParentContextIcons::class.java)
    val inlay = IconLoader.getIcon("/icons/parentContextInlay.svg", ParentContextIcons::class.java)
}

internal fun List<HonoParentTarget>.hasMultipleParents() = any { it.element != first().element }

internal fun parentNavigator(targets: List<HonoParentTarget>): PsiTargetNavigator<HonoParentTarget> {
    // Several outer routes can all lead to the same immediate parent.
    val choices = if (targets.hasMultipleParents()) targets else targets.take(1)
    return PsiTargetNavigator(choices).presentationProvider { target ->
        val file = target.containingFile
        val path = file.virtualFile.presentableUrl.removePrefix("${target.project.basePath}/")
        val line = file.viewProvider.document?.getLineNumber(target.textOffset)?.plus(1)
        TargetPresentation.builder(target.fullPath)
            .icon(ParentContextIcons.menu)
            .locationText(if (line == null) path else "$path:$line")
            .presentation()
    }
}

internal fun navigateToParentContext(editor: Editor, source: SmartPsiElementPointer<out JSCallExpression>) {
    val project = editor.project ?: return
    // A different file can add, remove, or retarget a mount while the menu or hint is visible.
    ReadAction.nonBlocking<HonoSitePaths?> {
        val call = source.element ?: return@nonBlocking null
        val site = HonoRouterResolver().navigationSite(call) ?: return@nonBlocking null
        HonoProjectModel.mounts(project).pathsFor(site)
    }.withDocumentsCommitted(project)
        .inSmartMode(project)
        .expireWith(project)
        .expireWhen { editor.isDisposed }
        .finishOnUiThread(ModalityState.defaultModalityState()) { paths ->
            if (paths == null || paths.fullPaths.isEmpty() || editor.isDisposed) return@finishOnUiThread
            if (paths.parents.isEmpty()) {
                HintManager.getInstance().showInformationHint(editor, message("navigation.parent.top.level"))
            } else {
                parentNavigator(paths.parents).navigate(editor, message("navigation.parent.chooser"))
            }
        }
        .submit(AppExecutorUtil.getAppExecutorService())
}
