package io.github.darleywey.honoendpoints.endpoints

import com.intellij.microservices.url.HTTP_SCHEMES
import com.intellij.microservices.url.HttpUrlResolver
import com.intellij.microservices.url.UrlResolveRequest
import com.intellij.microservices.url.UrlResolver
import com.intellij.microservices.url.UrlResolverFactory
import com.intellij.microservices.url.UrlTargetInfo
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.psi.util.CachedValue
import io.github.darleywey.honoendpoints.framework.HonoFrameworkDetector
import io.github.darleywey.honoendpoints.project.HonoProjectModel
import java.util.concurrent.ConcurrentHashMap

class HonoUrlResolverFactory : UrlResolverFactory {
    override fun forProject(project: Project): UrlResolver = HonoUrlResolver(project)
}

internal class HonoUrlResolver(private val project: Project) : HttpUrlResolver() {
    private fun isProjectReady(): Boolean =
        !project.isDisposed && !DumbService.isDumb(project) && HonoFrameworkDetector.isPresent(project)

    override fun resolve(request: UrlResolveRequest): Iterable<UrlTargetInfo> {
        if (!isProjectReady()) return emptyList()
        val scheme = request.schemeHint
        if (scheme != null && scheme !in HTTP_SCHEMES) return emptyList()
        // Hono dispatches HEAD through GET for every URL reference provider.
        val method = request.method?.let { if (it.equals("HEAD", ignoreCase = true)) "GET" else it }
        val graph = HonoProjectModel.routeGraph(project)
        val patterns = HonoProjectModel.cachedMap(project, PATTERNS_KEY)
        val matches = buildList {
            for (endpoint in graph.endpointsForRequest(request.authorityHint)) {
                ProgressManager.checkCanceled()
                if (method != null && !endpoint.method.equals(method, ignoreCase = true)) continue
                if (!endpoint.target.isValid || !endpoint.source.isValid) continue
                val variant = patterns.computeIfAbsent(endpoint.path, ::HonoUrlPattern).matchingVariant(request.path)
                    ?: continue
                add(HonoUrlTargetInfo.forResolver(endpoint, variant))
            }
        }
        // Prefix and trailing-template lookups end with `Undefined` (e.g. `/mirror/${..}`).
        // Prefer matches at the same segment depth so a deeper literal+wildcard route (like `/mirror/files/*`)
        // does not shadow `/mirror/:id` when IntelliJ's MultiPathBestMatcher ranks purely by exact-segment count.
        if (matches.size > 1 && request.path.hasTrailingUndefined()) {
            val depth = request.path.nonEmptySegmentCount()
            val sameDepth = matches.filter { it.path.nonEmptySegmentCount() == depth }
            if (sameDepth.isNotEmpty()) return sameDepth
        }
        return matches
    }

    override fun getVariants(): Iterable<UrlTargetInfo> {
        if (!isProjectReady()) return emptyList()
        val graph = HonoProjectModel.routeGraph(project)
        val patterns = HonoProjectModel.cachedMap(project, PATTERNS_KEY)
        return buildList {
            for (endpoint in graph.endpoints) {
                ProgressManager.checkCanceled()
                if (!endpoint.target.isValid || !endpoint.source.isValid) continue
                val pattern = patterns.computeIfAbsent(endpoint.path, ::HonoUrlPattern)
                for (variant in pattern.variants) {
                    add(HonoUrlTargetInfo.forResolver(endpoint, variant))
                }
            }
        }
    }

    companion object {
        private val PATTERNS_KEY = Key.create<CachedValue<ConcurrentHashMap<String, HonoUrlPattern>>>("hono.url.patterns")

        internal fun pattern(project: Project, template: String): HonoUrlPattern =
            HonoProjectModel.cachedMap(project, PATTERNS_KEY).computeIfAbsent(template, ::HonoUrlPattern)
    }
}
