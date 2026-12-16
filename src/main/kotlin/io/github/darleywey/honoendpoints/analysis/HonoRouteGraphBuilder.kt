package io.github.darleywey.honoendpoints.analysis

import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSRecursiveWalkingElementVisitor
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import io.github.darleywey.honoendpoints.model.HonoEndpoint
import io.github.darleywey.honoendpoints.model.HonoMount
import io.github.darleywey.honoendpoints.model.HonoMountIndex
import io.github.darleywey.honoendpoints.model.HonoRouteDefinition
import io.github.darleywey.honoendpoints.model.HonoRouteGraph
import io.github.darleywey.honoendpoints.model.HonoRouter
import io.github.darleywey.honoendpoints.model.HonoRouterPlacement

internal class HonoRouteGraphBuilder(private val resolver: HonoRouterResolver) {
    private val definitions = mutableListOf<HonoRouteDefinition>()
    private val mounts = mutableListOf<HonoMount>()

    fun collect(file: PsiFile) {
        file.accept(object : JSRecursiveWalkingElementVisitor() {
            override fun visitJSCallExpression(call: JSCallExpression) {
                ProgressManager.checkCanceled()
                super.visitJSCallExpression(call)
                collectCall(call)
            }
        })
    }

    fun collect(file: PsiFile, callNameOffsets: Collection<Int>) {
        for (offset in callNameOffsets) {
            ProgressManager.checkCanceled()
            val call = file.findElementAt(offset)?.let(::methodCallAtNameLeaf) ?: continue
            collectCall(call)
        }
    }

    private fun collectCall(call: JSCallExpression) {
        val mount = resolver.mount(call)
        if (mount != null) mounts.add(mount) else resolver.routeDefinition(call)?.let(definitions::add)
    }

    fun build(): HonoRouteGraph {
        val index = HonoMountIndex(mounts)
        val results = linkedMapOf<EndpointKey, HonoEndpoint>()
        val methodsByPath = mutableMapOf<String, MutableMap<HonoRouterPlacement, MutableSet<String>>>()
        for (definition in definitions) {
            index.forEachPlacement(definition.view.router, definition.source) { placement ->
                val path = definition.view.fullPath(placement.prefix, definition.localPath)
                results.getOrPut(EndpointKey(definition.method, path, definition.source)) {
                    HonoEndpoint(definition.method, path, definition.source, definition.target, placement.mount != null)
                }
                val methodsByPlacement = methodsByPath.getOrPut(path, ::mutableMapOf)
                methodsByPlacement.getOrPut(placement, ::linkedSetOf).add(definition.method)
            }
        }
        val knownRouters = linkedSetOf<HonoRouter>()
        val definitionsByRouter = definitions.groupBy { it.view.router }
        knownRouters.addAll(definitionsByRouter.keys)
        for (mount in mounts) {
            knownRouters.add(mount.parent.router)
            knownRouters.add(mount.child)
        }
        return HonoRouteGraph(results.values.toList(), index, methodsByPath, definitionsByRouter, knownRouters)
    }

    private data class EndpointKey(val method: String, val path: String, val source: JSCallExpression)
}

/** Returns the call whose method name identifier is anchored at [leaf]. */
internal fun methodCallAtNameLeaf(leaf: PsiElement): JSCallExpression? {
    if (leaf.firstChild != null) return null
    val reference = leaf.parent as? JSReferenceExpression ?: return null
    if (reference.referenceNameElement != leaf) return null
    val call = reference.parent as? JSCallExpression ?: return null
    return call.takeIf { it.methodExpression == reference }
}
