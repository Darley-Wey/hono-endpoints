package io.github.darleywey.honoendpoints.gutter

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProviderDescriptor
import com.intellij.icons.AllIcons
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSNewExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.psi.PsiElement
import io.github.darleywey.honoendpoints.HonoBundle.message
import io.github.darleywey.honoendpoints.analysis.HonoProjectScanner
import io.github.darleywey.honoendpoints.analysis.HonoRouterResolver
import io.github.darleywey.honoendpoints.framework.HonoFrameworkDetector
import io.github.darleywey.honoendpoints.framework.HonoSymbols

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
        for (leaf in elements) {
            ProgressManager.checkCanceled()
            val call = gutterCall(leaf) ?: continue
            if (!honoPresent) return
            val site = resolver.navigationSite(call) ?: continue
            val tooltip = if (site.method == null) message("navigation.router.tooltip") else message("navigation.endpoint.tooltip")
            result.add(LineMarkerInfo(
                leaf, leaf.textRange, icon, { tooltip }, ::showHonoGutterMenu,
                GutterIconRenderer.Alignment.RIGHT, { tooltip },
            ))
        }
    }
}

/** Match only the identifier leaf so each chained call is anchored to its own line. */
internal fun gutterCall(leaf: PsiElement): JSCallExpression? {
    if (leaf.firstChild != null) return null
    val reference = leaf.parent as? JSReferenceExpression ?: return null
    if (reference.referenceNameElement != leaf) return null
    val call = reference.parent as? JSCallExpression ?: return null
    if (call.methodExpression != reference) return null
    val name = reference.referenceName
    return call.takeIf { it is JSNewExpression || name == "route" || name == "basePath" || HonoSymbols.isHttpMethod(name) }
}
