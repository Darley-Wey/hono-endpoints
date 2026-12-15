package io.github.darleywey.honoendpoints.gutter

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProviderDescriptor
import com.intellij.icons.AllIcons
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSNewExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.psi.PsiElement
import io.github.darleywey.honoendpoints.HonoBundle.message
import io.github.darleywey.honoendpoints.analysis.HonoProjectScanner
import io.github.darleywey.honoendpoints.analysis.HonoRouterResolver
import io.github.darleywey.honoendpoints.analysis.methodCallAtNameLeaf
import io.github.darleywey.honoendpoints.framework.HonoFrameworkDetector
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import io.github.darleywey.honoendpoints.project.HonoProjectModel

class HonoLineMarkerProvider : LineMarkerProviderDescriptor() {
    override fun getName() = message("navigation.name")
    override fun getIcon() = AllIcons.Gutter.Web
    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? = null

    override fun collectSlowLineMarkers(elements: List<PsiElement>, result: MutableCollection<in LineMarkerInfo<*>>) {
        val file = elements.firstOrNull()?.containingFile ?: return
        val virtualFile = file.virtualFile ?: return
        val project = file.project
        if (DumbService.isDumb(project) || !HonoProjectScanner.isProjectSource(project, virtualFile)) return

        val resolver = HonoRouterResolver()
        val honoPresent by lazy(LazyThreadSafetyMode.NONE) { HonoFrameworkDetector.isPresent(project) }
        val graph by lazy(LazyThreadSafetyMode.NONE) { HonoProjectModel.routeGraph(project) }
        val stamp by lazy(LazyThreadSafetyMode.NONE) {
            // Warm the route graph before reading the stamp so both reflect the same state.
            graph
            HonoProjectModel.modificationStamp(project)
        }
        val moduleName by lazy(LazyThreadSafetyMode.NONE) { ModuleUtilCore.findModuleForFile(virtualFile, project)?.name }
        for (leaf in elements) {
            ProgressManager.checkCanceled()
            val call = gutterCall(leaf) ?: continue
            if (!honoPresent) return
            val site = resolver.navigationSite(call) ?: continue
            val snapshot = HonoGutterSnapshot.forSite(stamp, site, graph, moduleName)
            val tooltip = if (site.method == null) message("navigation.router.tooltip") else message("navigation.endpoint.tooltip")
            result.add(LineMarkerInfo(
                leaf, leaf.textRange, icon, { tooltip },
                { event, anchor -> showHonoGutterMenu(event, anchor, snapshot) },
                GutterIconRenderer.Alignment.RIGHT, { tooltip },
            ))
        }
    }
}

/** Match only the identifier leaf so each chained call is anchored to its own line. */
internal fun gutterCall(leaf: PsiElement): JSCallExpression? {
    val call = methodCallAtNameLeaf(leaf) ?: return null
    val name = (call.methodExpression as JSReferenceExpression).referenceName
    return call.takeIf { it is JSNewExpression || name == "route" || name == "basePath" || HonoSymbols.isHttpMethod(name) }
}
