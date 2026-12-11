package io.github.darleywey.honoendpoints.model

import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.lang.javascript.psi.JSNewExpression
import com.intellij.lang.javascript.psi.JSParenthesizedExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.psi.NavigatablePsiElement
import com.intellij.psi.PsiElement
import io.github.darleywey.honoendpoints.framework.HonoPath
import io.github.darleywey.honoendpoints.framework.HonoSymbols

/** One Hono instance. Identity is the constructor's file and offset, not a PSI wrapper. */
internal class HonoRouter(val constructor: JSNewExpression) {
    private val fileUrl = constructor.containingFile?.virtualFile?.url
    private val offset = constructor.textRange.startOffset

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

internal data class HonoRouteGraph(
    val endpoints: List<HonoEndpoint> = emptyList(),
    val mounts: HonoMountIndex = HonoMountIndex(),
    private val methodsByPath: Map<String, Map<HonoRouterPlacement, Set<String>>> = emptyMap(),
) {
    fun requestMethods(site: HonoNavigationSite, fullPath: String): Set<String> {
        site.method?.let { return setOf(it) }
        return buildSet {
            for ((placement, methods) in methodsByPath[fullPath].orEmpty()) {
                if (placement.containsSiteAt(site, fullPath)) addAll(methods)
            }
        }
    }

    val groups = endpoints.groupBy { it.source.containingFile }
        .map { (file, routes) -> HonoEndpointGroup(file, routes.sortedBy { it.source.textRange.endOffset }) }
        .sortedBy { it.file.virtualFile?.path.orEmpty() }
}
