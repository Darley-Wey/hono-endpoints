package io.github.darleywey.honoendpoints.project

import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.ModificationTracker
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import io.github.darleywey.honoendpoints.analysis.HonoProjectScanner
import io.github.darleywey.honoendpoints.model.HonoEndpointGroup
import io.github.darleywey.honoendpoints.model.HonoMountIndex
import io.github.darleywey.honoendpoints.model.HonoRouteGraph

/** Project-level cache; the Endpoints adapter never scans PSI on its own. */
object HonoProjectModel {
    private val ROUTES_KEY = Key.create<CachedValue<HonoRouteGraph>>("hono.routes.graph")
    private val MOUNTS_KEY = Key.create<CachedValue<HonoMountIndex>>("hono.routes.mounts")

    fun invalidationTrackers(project: Project): Array<ModificationTracker> = arrayOf(
        PsiModificationTracker.getInstance(project),
        ProjectRootModificationTracker.getInstance(project),
        VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
        DumbService.getInstance(project).modificationTracker,
    )

    fun modificationTracker(project: Project): ModificationTracker = ModificationTracker {
        invalidationTrackers(project).sumOf { it.modificationCount }
    }

    fun endpointGroups(project: Project): List<HonoEndpointGroup> = routeGraph(project).groups

    internal fun mounts(project: Project): HonoMountIndex {
        if (project.isDisposed || DumbService.isDumb(project)) return HonoMountIndex()
        project.getUserData(ROUTES_KEY)?.upToDateOrNull?.get()?.let { return it.mounts }
        return CachedValuesManager.getManager(project).getCachedValue(project, MOUNTS_KEY, {
            CachedValueProvider.Result.create(HonoProjectScanner.scanMounts(project), *invalidationTrackers(project))
        }, false)
    }

    internal fun routeGraph(project: Project): HonoRouteGraph {
        if (project.isDisposed || DumbService.isDumb(project)) return HonoRouteGraph()
        return CachedValuesManager.getManager(project).getCachedValue(project, ROUTES_KEY, {
            CachedValueProvider.Result.create(
                HonoProjectScanner.scanGraph(project),
                *invalidationTrackers(project),
            )
        }, false)
    }
}
