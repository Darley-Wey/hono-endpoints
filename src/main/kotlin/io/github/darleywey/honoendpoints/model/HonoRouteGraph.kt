package io.github.darleywey.honoendpoints.model

import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.lang.javascript.psi.JSNewExpression
import com.intellij.lang.javascript.psi.JSParenthesizedExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.NavigatablePsiElement
import com.intellij.psi.PsiElement
import io.github.darleywey.honoendpoints.framework.HonoPath
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One Hono instance. Identity is the constructor's file and offset, not a PSI wrapper. */
internal class HonoRouter(val constructor: JSNewExpression) {
    private val fileUrl = constructor.containingFile?.virtualFile?.url
    private val offset = constructor.textRange.startOffset

    // UrlResolveRequest carries only scheme, authority, path and method.
    val requestAuthority by lazy(LazyThreadSafetyMode.PUBLICATION) {
        "hono-router:" + UUID.nameUUIDFromBytes("$fileUrl:$offset".toByteArray())
    }

    val declaration: NavigatablePsiElement by lazy(LazyThreadSafetyMode.PUBLICATION) {
        var value: JSExpression = constructor
        while (true) {
            val parent = value.parent
            if (parent is JSParenthesizedExpression) {
                value = parent
                continue
            }
            val reference = parent as? JSReferenceExpression ?: break
            val call = reference.parent as? JSCallExpression ?: break
            if (reference.qualifier != value || call.methodExpression != reference) break
            val method = reference.referenceName ?: break
            if (method != "basePath" && !HonoSymbols.isTransparentChainMethod(method)) break
            value = call
        }
        (value.parent as? JSVariable)?.takeIf { it.initializer == value } ?: constructor
    }

    override fun equals(other: Any?): Boolean =
        other is HonoRouter && fileUrl == other.fileUrl && offset == other.offset

    override fun hashCode(): Int = 31 * (fileUrl?.hashCode() ?: 0) + offset

    override fun toString(): String = "HonoRouter($fileUrl:$offset)"
}

/** A view onto a router: the same route table plus a basePath. */
internal data class HonoRouterView(
    val router: HonoRouter,
    val basePath: String,
    val basePathTarget: JSLiteralExpression? = null,
) {
    fun fullPath(mountPrefix: String, localPath: String): String = HonoPath.merge(mountPrefix, basePath, localPath)
}

internal data class HonoNavigationSite(
    val source: JSCallExpression,
    val view: HonoRouterView,
    val path: JSLiteralExpression?,
    val method: String? = null,
    val isMount: Boolean = false,
) {
    fun fullPath(prefix: String): String = view.fullPath(prefix, path?.stringValue ?: "/")

    val anchor: PsiElement get() {
        path?.let { return it }
        val declaration = view.router.declaration
        return (declaration as? JSVariable)?.nameIdentifier ?: declaration
    }
}

internal data class HonoRouteDefinition(
    val method: String,
    val localPath: String,
    val view: HonoRouterView,
    val source: JSCallExpression,
    val target: JSLiteralExpression,
)

internal data class HonoMount(
    val parent: HonoRouterView,
    val child: HonoRouter,
    val prefix: String,
    val source: JSCallExpression,
    val target: JSLiteralExpression,
)

internal data class HonoRouterRoute(
    val method: String,
    val path: String,
    val source: JSCallExpression,
    val target: JSLiteralExpression,
    val placement: HonoRouterPlacement,
)

internal class HonoRouteGraph(
    val endpoints: List<HonoEndpoint> = emptyList(),
    val mounts: HonoMountIndex = HonoMountIndex(),
    private val methodsByPath: Map<String, Map<HonoRouterPlacement, Set<String>>> = emptyMap(),
    private val definitionsByRouter: Map<HonoRouter, List<HonoRouteDefinition>> = emptyMap(),
    private val knownRouters: Set<HonoRouter> = emptySet(),
) {
    private val routesByRouter = ConcurrentHashMap<HonoRouter, List<HonoRouterRoute>>()
    private val endpointsByPathMap: Map<String, List<HonoEndpoint>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        endpoints.groupBy { it.path }
    }
    private val declarationTargets: Set<PsiElement> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        endpoints.mapTo(hashSetOf()) { it.target }
    }

    fun isDeclarationTarget(element: PsiElement): Boolean = element in declarationTargets

    fun requestMethods(site: HonoNavigationSite, fullPath: String): Set<String> {
        site.method?.let { return setOf(it) }
        return buildSet {
            for ((placement, methods) in methodsByPath[fullPath].orEmpty()) {
                if (placement.containsSiteAt(site, fullPath)) addAll(methods)
            }
        }
    }

    private val routersByAuthority by lazy(LazyThreadSafetyMode.PUBLICATION) {
        knownRouters.associateBy { it.requestAuthority }
    }

    private val requestEndpoints = ConcurrentHashMap<HonoRouter, Set<HonoEndpoint>>()

    fun endpointsForRequest(authority: String?): Collection<HonoEndpoint> {
        if (authority == null || !authority.startsWith("hono-router:")) return endpoints
        val router = routersByAuthority[authority] ?: return emptyList()
        return requestEndpoints.getOrPut(router) {
            buildSet {
                for (route in routesFrom(router)) {
                    ProgressManager.checkCanceled()
                    // Direct requests see the live router. Prefixes only align the injected URL
                    // with the IDE context, they do not expose late registrations on the parent.
                    for (placement in mounts.placementsFor(router)) {
                        val path = HonoPath.merge(placement.prefix, route.path)
                        add(HonoEndpoint(route.method, path, route.source, route.target, placement.mount != null))
                    }
                }
            }
        }
    }

    fun containsRouter(router: HonoRouter): Boolean = router in knownRouters

    fun endpointsForPath(path: String): List<HonoEndpoint> = endpointsByPathMap[path].orEmpty()

    /** Routes reachable from [router] using paths relative to [router], preserving `.route()` snapshots. */
    fun routesFrom(router: HonoRouter): List<HonoRouterRoute> {
        if (router !in knownRouters) return emptyList()
        return routesByRouter.getOrPut(router) {
            val seen = linkedMapOf<Triple<String, String, JSCallExpression>, HonoRouterRoute>()
            for (placement in mounts.descendantPlacements(router)) {
                ProgressManager.checkCanceled()
                for (definition in definitionsByRouter[placement.router].orEmpty()) {
                    if (!placement.includes(definition.source)) continue
                    val path = definition.view.fullPath(placement.prefix, definition.localPath)
                    seen.putIfAbsent(
                        Triple(definition.method, path, definition.source),
                        HonoRouterRoute(definition.method, path, definition.source, definition.target, placement),
                    )
                }
            }
            seen.values.toList()
        }
    }

    /** Expands a [route] relative to [router] into the full mounted paths produced when [router] is itself mounted. */
    fun fullPathsFor(router: HonoRouter, route: HonoRouterRoute): List<String> {
        var top = route.placement
        while (top.parent != null && top.parent.parent != null) top = top.parent
        val rootRegistration = top.mount?.source ?: route.source
        return mounts.placementsFor(router)
            .filter { it.mount?.parent?.router != router && it.includes(rootRegistration) }
            .map { HonoPath.merge(it.prefix, route.path) }
            .distinct()
    }

    fun routersIn(directory: VirtualFile): List<HonoRouter> {
        val canonicalDir = directory.canonicalFile ?: directory
        return knownRouters.filter { router ->
            if (!router.constructor.isValid) return@filter false
            val file = router.constructor.containingFile?.originalFile?.virtualFile ?: return@filter false
            VfsUtilCore.isAncestor(directory, file, true) ||
                VfsUtilCore.isAncestor(canonicalDir, file.canonicalFile ?: file, true)
        }
    }

    fun rootRoutersIn(directory: VirtualFile): List<HonoRouter> {
        val inDirectory = routersIn(directory)
        val inDirectorySet = inDirectory.toHashSet()
        return inDirectory.filter { !mounts.hasNonSelfParentIn(it, inDirectorySet) }
    }

    val groups = endpoints.groupBy { it.source.containingFile }
        .map { (file, routes) -> HonoEndpointGroup(file, routes.sortedBy { it.source.textRange.endOffset }) }
        .sortedBy { it.file.virtualFile?.path.orEmpty() }
}
