package io.github.darleywey.honoendpoints.gutter

import com.intellij.psi.NavigatablePsiElement
import io.github.darleywey.honoendpoints.framework.HonoPath
import io.github.darleywey.honoendpoints.model.HonoMountIndex
import io.github.darleywey.honoendpoints.model.HonoNavigationSite

/** Keep each complete URL attached to its clickable parent, even when several URLs reach the same PSI. */
internal data class HonoParentTarget(val fullPath: String, val element: NavigatablePsiElement) : NavigatablePsiElement by element {
    // Kotlin delegation does not forward the platform's default navigation methods.
    override fun canNavigate() = element.canNavigate()
    override fun canNavigateToSource() = element.canNavigateToSource()
    override fun navigate(requestFocus: Boolean) = element.navigate(requestFocus)
    override fun navigationRequest() = element.navigationRequest()
}

internal data class HonoSitePaths(val fullPaths: List<String>, val parents: List<HonoParentTarget>) {
    val inlayText: String get() {
        val path = HonoPath.commonPathMasked(fullPaths)
        return if (parents.hasMultipleParents()) "▾ $path" else path
    }
}

internal fun HonoMountIndex.pathsFor(site: HonoNavigationSite): HonoSitePaths {
    val paths = sortedSetOf<String>()
    val targets = mutableSetOf<HonoParentTarget>()
    forEachPlacement(site.view.router, site.source) { placement ->
        val path = site.fullPath(placement.prefix)
        paths.add(path)
        val parent = site.view.basePathTarget ?: placement.mount?.target ?: site.view.router.declaration.takeIf { site.path != null }
        if (parent != null) targets.add(HonoParentTarget(path, parent))
    }
    val parents = targets.sortedWith(compareBy({ it.fullPath }, { it.containingFile.virtualFile.path }, { it.textOffset }))
    return HonoSitePaths(paths.toList(), parents)
}
