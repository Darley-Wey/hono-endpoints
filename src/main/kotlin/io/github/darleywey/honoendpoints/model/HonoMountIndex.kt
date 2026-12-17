package io.github.darleywey.honoendpoints.model

import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSNewExpression
import com.intellij.openapi.progress.ProgressManager
import java.util.concurrent.ConcurrentHashMap

/** A route table reached through a particular sequence of Hono .route() copies. */
internal class HonoRouterPlacement(
    val router: HonoRouter,
    val prefix: String = "/",
    val mount: HonoMount? = null,
    val parent: HonoRouterPlacement? = null,
) {
    /** A mount copies the child registrations that exist at the time of the call. */
    fun includes(registration: JSCallExpression): Boolean {
        val mountCall = mount?.source ?: return true
        if (registration is JSNewExpression) return true
        if (mountCall == registration) return false
        return registration.containingFile != mountCall.containingFile ||
            registration.textRange.endOffset <= mountCall.textRange.endOffset
    }

    fun containsSiteAt(site: HonoNavigationSite, path: String): Boolean {
        var placement: HonoRouterPlacement? = this
        while (placement != null) {
            ProgressManager.checkCanceled()
            if (placement.matchesSite(site, path)) return true
            placement = placement.parent
        }
        return false
    }

    private fun matchesSite(site: HonoNavigationSite, path: String): Boolean {
        if (site.isMount) return mount?.source == site.source && prefix == path
        return router == site.view.router && includes(site.source) && site.fullPath(prefix) == path
    }
}

/** Both the editor and Endpoints use these placements. An editor lookup walks only the router's ancestors. */
internal class HonoMountIndex(mounts: Collection<HonoMount> = emptyList()) {
    private val incoming = mounts.groupBy { it.child }
    private val outgoing = mounts.groupBy { it.parent.router }
    private val cache = ConcurrentHashMap<HonoRouter, List<HonoRouterPlacement>>()
    private val descendantCache = ConcurrentHashMap<HonoRouter, List<HonoRouterPlacement>>()

    fun placementsFor(router: HonoRouter): List<HonoRouterPlacement> = cache.getOrPut(router) {
        if (router !in incoming) listOf(HonoRouterPlacement(router)) else expandTo(router)
    }

    fun hasNonSelfParentIn(router: HonoRouter, routers: Set<HonoRouter>): Boolean =
        incoming[router].orEmpty().any { it.parent.router != router && it.parent.router in routers }

    fun descendantPlacements(root: HonoRouter): List<HonoRouterPlacement> = descendantCache.getOrPut(root) {
        val result = mutableListOf<HonoRouterPlacement>()
        val visiting = mutableSetOf<HonoMount>()
        fun visit(placement: HonoRouterPlacement) {
            ProgressManager.checkCanceled()
            result.add(placement)
            for (mount in outgoing[placement.router].orEmpty()) {
                if (!placement.includes(mount.source) || !visiting.add(mount)) continue
                val prefix = mount.parent.fullPath(placement.prefix, mount.prefix)
                visit(HonoRouterPlacement(mount.child, prefix, mount, placement))
                visiting.remove(mount)
            }
        }
        visit(HonoRouterPlacement(root))
        result
    }

    inline fun forEachPlacement(router: HonoRouter, registration: JSCallExpression, visit: (HonoRouterPlacement) -> Unit) {
        for (placement in placementsFor(router)) {
            ProgressManager.checkCanceled()
            if (placement.includes(registration)) visit(placement)
        }
    }

    private fun expandTo(target: HonoRouter): List<HonoRouterPlacement> {
        val ancestors = linkedSetOf<HonoRouter>()
        val outgoing = mutableMapOf<HonoRouter, MutableList<HonoMount>>()
        fun collect(router: HonoRouter) {
            ProgressManager.checkCanceled()
            if (!ancestors.add(router)) return
            for (mount in incoming[router].orEmpty()) {
                outgoing.getOrPut(mount.parent.router, ::mutableListOf).add(mount)
                collect(mount.parent.router)
            }
        }
        collect(target)

        val result = mutableListOf<HonoRouterPlacement>()
        val visiting = mutableSetOf<HonoMount>()
        fun visit(placement: HonoRouterPlacement) {
            ProgressManager.checkCanceled()
            if (placement.router == target) result.add(placement)
            for (mount in outgoing[placement.router].orEmpty()) {
                if (!placement.includes(mount.source) || !visiting.add(mount)) continue
                val prefix = mount.parent.fullPath(placement.prefix, mount.prefix)
                visit(HonoRouterPlacement(mount.child, prefix, mount, placement))
                visiting.remove(mount)
            }
        }
        // A self-copy adds routes to the same table and leaves the original root accessible.
        val roots = ancestors.filter { router -> incoming[router].orEmpty().all { it.parent.router == router } }
        roots.ifEmpty { ancestors.toList() }.forEach { visit(HonoRouterPlacement(it)) }
        return result
    }
}
