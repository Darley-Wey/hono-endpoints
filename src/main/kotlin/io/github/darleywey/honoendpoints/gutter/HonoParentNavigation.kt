package io.github.darleywey.honoendpoints.gutter

import com.intellij.codeInsight.hint.HintManager
import com.intellij.codeInsight.navigation.ItemWithPresentation
import com.intellij.ide.util.EditSourceUtil
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbModeBlockedFunctionality
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.util.IconLoader
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.ui.list.buildTargetPopupWithMultiSelect
import com.intellij.util.concurrency.AppExecutorUtil
import io.github.darleywey.honoendpoints.HonoBundle.message
import io.github.darleywey.honoendpoints.analysis.HonoRouterResolver
import io.github.darleywey.honoendpoints.project.HonoProjectModel

internal object ParentContextIcons {
    val menu = IconLoader.getIcon("/icons/parentContext.svg", ParentContextIcons::class.java)
    val inlay = IconLoader.getIcon("/icons/parentContextInlay.svg", ParentContextIcons::class.java)
}

internal fun List<HonoParentTarget>.hasMultipleParents() = any { it.element != first().element }

internal fun parentNavigationItems(targets: List<HonoParentTarget>): List<ItemWithPresentation> {
    // Several outer routes can all lead to the same immediate parent.
    val choices = if (targets.hasMultipleParents()) targets else targets.take(1)
    return choices.map { target ->
        val element = target.element
        val file = element.containingFile
        val path = file.virtualFile.presentableUrl.removePrefix("${element.project.basePath}/")
        val line = file.viewProvider.document?.getLineNumber(element.textOffset)?.plus(1)
        val presentation = TargetPresentation.builder(target.fullPath)
            .icon(ParentContextIcons.menu)
            .locationText(if (line == null) path else "$path:$line")
            .presentation()
        ItemWithPresentation(SmartPointerManager.createPointer(element), presentation)
    }
}

private fun navigateToParentItem(item: ItemWithPresentation): Boolean =
    item.dereference()?.let(EditSourceUtil::navigateToPsiElement) ?: true

internal fun parentNavigationPopup(items: List<ItemWithPresentation>, title: String): JBPopup =
    buildTargetPopupWithMultiSelect(items, { it.presentation }, ::navigateToParentItem)
        .setTitle(title)
        .createPopup()

private object ParentNavigationCoalesceKey

internal fun navigateToParentContext(editor: Editor, source: SmartPsiElementPointer<out JSCallExpression>) {
    val project = editor.project ?: return
    if (DumbService.isDumb(project)) {
        DumbService.getInstance(project).showDumbModeNotificationForFunctionality(
            message("navigation.parent"),
            DumbModeBlockedFunctionality.GotoTarget,
        )
        return
    }
    // A different file can add, remove, or retarget a mount while the menu or hint is visible.
    ReadAction.nonBlocking<List<ItemWithPresentation>?> {
        val call = source.element ?: return@nonBlocking null
        val site = HonoRouterResolver().navigationSite(call) ?: return@nonBlocking null
        val paths = HonoProjectModel.mounts(project).pathsFor(site)
        if (paths.fullPaths.isEmpty()) return@nonBlocking null
        parentNavigationItems(paths.parents)
    }.coalesceBy(ParentNavigationCoalesceKey, editor)
        .withDocumentsCommitted(project)
        .inSmartMode(project)
        .expireWith(project)
        .expireWhen { editor.isDisposed }
        .finishOnUiThread(ModalityState.defaultModalityState()) { items ->
            if (items == null || editor.isDisposed) return@finishOnUiThread
            when (items.size) {
                0 -> HintManager.getInstance().showInformationHint(editor, message("navigation.parent.top.level"))
                1 -> navigateToParentItem(items.single())
                else -> parentNavigationPopup(items, message("navigation.parent.chooser")).showInBestPositionFor(editor)
            }
        }
        .submit(AppExecutorUtil.getAppExecutorService())
}
