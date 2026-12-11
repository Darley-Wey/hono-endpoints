package io.github.darleywey.honoendpoints.gutter

import com.intellij.codeInsight.hint.HintManager
import com.intellij.find.FindManager
import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.microservices.endpoints.EndpointsProvider
import com.intellij.microservices.endpoints.EndpointsViewOpener
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.AnActionWrapper
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.wm.ToolWindowEP
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPointerManager
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.concurrency.AppExecutorUtil
import io.github.darleywey.honoendpoints.HonoBundle.message
import io.github.darleywey.honoendpoints.analysis.HonoRouterResolver
import io.github.darleywey.honoendpoints.endpoints.HonoUrlTargetInfo
import io.github.darleywey.honoendpoints.framework.HonoPath
import io.github.darleywey.honoendpoints.model.HonoNavigationSite
import io.github.darleywey.honoendpoints.project.HonoProjectModel
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseEvent
import javax.swing.Icon

private const val GENERATE_REQUEST_ACTION = "com.intellij.httpClient.microservices.actions.HttpGenerateRequestFromEndpointsAction"

internal class HonoGutterContext(
    val site: HonoNavigationSite,
    val paths: HonoSitePaths,
    val urlTargets: Map<String, HonoUrlTargetInfo>,
    val moduleName: String?,
) {
    companion object {
        fun forAnchor(anchor: PsiElement): HonoGutterContext? {
            val call = gutterCall(anchor) ?: return null
            val site = HonoRouterResolver().navigationSite(call) ?: return null
            val graph = HonoProjectModel.routeGraph(call.project)
            val paths = graph.mounts.pathsFor(site)
            val targets = buildMap {
                for (path in paths.fullPaths) {
                    val methods = graph.requestMethods(site, path)
                    if (methods.isNotEmpty()) {
                        val target = site.path ?: site.view.router.declaration
                        put(path, HonoUrlTargetInfo(path, methods, target, call.takeIf { site.method != null }))
                    }
                }
            }
            return HonoGutterContext(site, paths, targets, ModuleUtilCore.findModuleForPsiElement(call)?.name)
        }
    }
}

internal fun showHonoGutterMenu(event: MouseEvent?, anchor: PsiElement) {
    val project = anchor.project
    val editor = event?.component?.let { CommonDataKeys.EDITOR.getData(DataManager.getInstance().getDataContext(it)) }
        ?: FileEditorManager.getInstance(project).selectedTextEditor ?: return
    if (PsiDocumentManager.getInstance(project).getPsiFile(editor.document) != anchor.containingFile) return
    val pointer = SmartPointerManager.createPointer(anchor)
    ReadAction.nonBlocking<HonoGutterContext?> { pointer.element?.let(HonoGutterContext::forAnchor) }
        .withDocumentsCommitted(project)
        .inSmartMode(project)
        .expireWith(project)
        .expireWhen { editor.isDisposed }
        .finishOnUiThread(ModalityState.defaultModalityState()) { context ->
            if (context != null && !editor.isDisposed && editor.contentComponent.isShowing) {
                showMenu(editor, event, context)
            }
        }
        .submit(AppExecutorUtil.getAppExecutorService())
}

internal fun HonoGutterContext.actions(editor: Editor): DefaultActionGroup {
    val project = requireNotNull(editor.project)
    val group = DefaultActionGroup()
    val fullPaths = paths.fullPaths
    if (fullPaths.isNotEmpty()) {
        group.add(pathAction(message("navigation.find.usages"), AllIcons.Actions.Find, fullPaths) { path ->
            val target = honoUsageTarget(project, path)
            if (target != null) FindManager.getInstance(project).findUsages(target)
            else HintManager.getInstance().showInformationHint(editor, message("navigation.find.usages.empty"))
        })
        ActionManager.getInstance().getAction(GENERATE_REQUEST_ACTION)?.let { generate ->
            for ((path, target) in urlTargets) {
                val methods = target.methods.joinToString("|", limit = 3)
                group.add(requestAction(generate, message("navigation.http.request", "$methods $path"), target))
            }
        }
    }
    endpointsWindowIcon(project)?.let { icon ->
        val title = message("navigation.show.endpoints", moduleName ?: project.name)
        group.add(DumbAwareAction.create(title, icon) {
            EndpointsViewOpener.showEndpointsWithFilter(project, moduleName, "Hono", null)
        }.apply { templatePresentation.setText(title, false) })
    }
    if (fullPaths.isNotEmpty()) {
        val pointer = SmartPointerManager.createPointer(site.source)
        group.add(DumbAwareAction.create(message("navigation.parent"), ParentContextIcons.menu) {
            navigateToParentContext(editor, pointer)
        })
        val displayPath = HonoPath.commonPathMasked(fullPaths)
        group.add(pathAction(message("navigation.copy.path", displayPath), AllIcons.Actions.Copy, fullPaths) { path ->
            CopyPasteManager.getInstance().setContents(StringSelection(path))
        })
    }
    return group
}

private fun endpointsWindowIcon(project: Project): Icon? {
    val id = EndpointsViewOpener.ENDPOINTS_TOOLWINDOW_ID
    ToolWindowManager.getInstance(project).getToolWindow(id)?.icon?.let { return it }
    // The window can be registered by its plugin before it has been created for this project.
    val extension = ToolWindowEP.EP_NAME.extensionList.firstOrNull { it.id == id } ?: return null
    val loader = extension.pluginDescriptor.pluginClassLoader ?: return null
    return extension.icon?.let { IconLoader.findIcon(it, loader) }
}

private fun pathAction(title: String, icon: Icon, paths: List<String>, perform: (String) -> Unit): AnAction {
    fun choice(label: String, path: String) = DumbAwareAction.create(label, icon) { perform(path) }
        .apply { templatePresentation.setText(label, false) }
    if (paths.size == 1) return choice(title, paths.single())
    return DefaultActionGroup(title, true).apply {
        templatePresentation.icon = icon
        templatePresentation.setText(title, false)
        paths.forEach { add(choice(it, it)) }
    }
}

private fun requestAction(generate: AnAction, title: String, target: HonoUrlTargetInfo): AnAction =
    object : AnActionWrapper(generate) {
        private val requests = target.requestTargets()

        init {
            templatePresentation.setText(title, false)
        }

        private fun requestEvent(event: AnActionEvent) = event.withDataContext(
            SimpleDataContext.getSimpleContext(EndpointsProvider.URL_TARGET_INFO, requests, event.dataContext),
        )

        override fun update(e: AnActionEvent) {
            super.update(requestEvent(e))
            e.presentation.setText(title, false)
        }

        override fun actionPerformed(e: AnActionEvent) = super.actionPerformed(requestEvent(e))
    }

internal fun HonoGutterContext.actionData(editor: Editor) = SimpleDataContext.builder()
    .setParent(DataManager.getInstance().getDataContext(editor.contentComponent))
    .add(CommonDataKeys.PROJECT, editor.project)
    .add(EndpointsProvider.URL_TARGET_INFO, urlTargets.values.toList())
    .build()

private fun showMenu(editor: Editor, event: MouseEvent?, context: HonoGutterContext) {
    val popup = JBPopupFactory.getInstance().createActionGroupPopup(
        null, context.actions(editor), context.actionData(editor), JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, false,
    )
    if (event != null && event.component.isShowing) popup.show(RelativePoint(event)) else popup.showInBestPositionFor(editor)
}
