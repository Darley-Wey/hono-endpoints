package io.github.darleywey.honoendpoints.gutter

import com.intellij.find.findUsages.FindUsagesHandler
import com.intellij.find.findUsages.FindUsagesHandlerFactory
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.microservices.url.Authority
import com.intellij.microservices.url.UrlPath
import com.intellij.microservices.url.UrlTargetInfo
import com.intellij.microservices.url.references.UrlPathReference
import com.intellij.microservices.url.references.UrlPathReferenceTarget
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.pom.PomNamedTarget
import com.intellij.pom.PomTargetPsiElement
import com.intellij.pom.references.PomService
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiReferenceBase
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.RequestResultProcessor
import com.intellij.psi.search.SearchScope
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import com.intellij.util.QueryExecutor
import com.intellij.util.indexing.FileBasedIndex
import io.github.darleywey.honoendpoints.analysis.HonoClientIndex
import io.github.darleywey.honoendpoints.analysis.HonoClientResolver
import io.github.darleywey.honoendpoints.analysis.HonoPackageResolver
import io.github.darleywey.honoendpoints.endpoints.HonoUrlPattern
import io.github.darleywey.honoendpoints.endpoints.HonoUrlResolver
import io.github.darleywey.honoendpoints.framework.HonoFrameworkDetector
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import io.github.darleywey.honoendpoints.project.HonoProjectModel
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal class HonoUsagePattern(
    val template: String,
    val rpcMethods: Set<String>? = null,
) : PomNamedTarget {
    override fun getName() = template
    override fun isValid() = true

    val urlPattern = HonoUrlPattern(template)
    val path = urlPattern.path
    val dynamic = urlPattern.dynamic
    val anchor = urlPattern.anchor

    fun matches(candidate: UrlPath): Boolean = urlPattern.matches(candidate)
}

internal fun honoUsageTarget(project: Project, fullPath: String, methods: Set<String>? = null): PsiElement? {
    val normalizedMethods = methods?.takeIf { it.isNotEmpty() }?.mapTo(linkedSetOf()) { it.uppercase(Locale.ROOT) }
    val pattern = HonoUsagePattern(fullPath, normalizedMethods)
    // Use a dedicated POM target so native, unconstrained variable matches cannot add false positives.
    if (pattern.dynamic) return PomService.convertToPsi(project, pattern)
    val info = object : UrlTargetInfo {
        override val path = pattern.path
        override val schemes = emptyList<String>()
        override val authorities = emptyList<Authority>()
        override val methods = normalizedMethods.orEmpty()
        override fun resolveToPsiElement(): PsiElement? = null
    }
    return UrlPathReference.createSearchableElement(project, info)
}

private val WORD_REGEX = Regex("[A-Za-z0-9_]+")

private data class HonoUrlSearchSpec(
    val pattern: HonoUrlPattern,
    val rpcMethods: Set<String>?,
    val searchUrlReferences: Boolean,
    val skipNativeDuplicates: Boolean,
    val nativeWord: String?,
)

private fun PsiElement.honoPattern(): HonoUsagePattern? = (this as? PomTargetPsiElement)?.target as? HonoUsagePattern

private fun PsiElement.honoEndpointSearchSpec(): HonoUrlSearchSpec? {
    val pom = this as? PomTargetPsiElement ?: return null
    val urlTarget = pom.target as? UrlPathReferenceTarget ?: return null
    val project = this.project
    if (project.isDisposed || DumbService.isDumb(project) || !HonoFrameworkDetector.isPresent(project)) return null
    val requests = urlTarget.context.resolveRequests.toList()
    val request = requests.firstOrNull() ?: return null
    val rawPath = "/" + request.path.getPresentation().removePrefix("/")
    val graph = HonoProjectModel.routeGraph(project)
    if (graph.endpointsForPath(rawPath).isEmpty()) return null
    val pattern = HonoUrlResolver.pattern(project, rawPath)
    val methods = urlTarget.context.methods.mapTo(linkedSetOf()) { it.uppercase(Locale.ROOT) }.ifEmpty { null }
    val nativeWord = if (pattern.dynamic) {
        (urlTarget as? PomNamedTarget)?.name?.let { name ->
            WORD_REGEX.findAll(name).maxByOrNull { it.value.length }?.value
        }
    } else {
        null
    }
    return HonoUrlSearchSpec(
        pattern = pattern,
        rpcMethods = methods,
        searchUrlReferences = pattern.dynamic,
        skipNativeDuplicates = true,
        nativeWord = nativeWord,
    )
}

class HonoPathUsagesHandlerFactory : FindUsagesHandlerFactory() {
    override fun canFindUsages(element: PsiElement): Boolean = element.honoPattern() != null

    override fun createFindUsagesHandler(element: PsiElement, forHighlightUsages: Boolean): FindUsagesHandler =
        object : FindUsagesHandler(element) {}
}

/**
 * Redirects dynamic `UrlPathReferenceTarget` searches (e.g. Find Usages from the Endpoints tool window)
 * to [HonoUsagePattern] before the platform's generic URL handler runs on literal `:param` segments.
 */
class HonoDynamicEndpointUsagesHandlerFactory : FindUsagesHandlerFactory() {
    override fun canFindUsages(element: PsiElement): Boolean =
        element.honoPattern() == null && element.honoEndpointSearchSpec()?.pattern?.dynamic == true

    override fun createFindUsagesHandler(element: PsiElement, forHighlightUsages: Boolean): FindUsagesHandler {
        val spec = element.honoEndpointSearchSpec() ?: return object : FindUsagesHandler(element) {}
        val replacement = PomService.convertToPsi(
            element.project,
            HonoUsagePattern(spec.pattern.template, spec.rpcMethods),
        )
        return object : FindUsagesHandler(element) {
            override fun getPrimaryElements(): Array<PsiElement> = arrayOf(replacement)
        }
    }
}

/**
 * Finds dynamic Hono URL references (where native word searches miss concrete final segments or
 * skip Hono regex/optional constraints) as well as Hono RPC client usages (`hc`, `testClient`,
 * and typed `AppClient` proxies) indexed by [HonoClientIndex].
 */
class HonoPathUsageSearcher : QueryExecutor<PsiReference, ReferencesSearch.SearchParameters> {
    override fun execute(parameters: ReferencesSearch.SearchParameters, consumer: Processor<in PsiReference>): Boolean {
        val target = parameters.elementToSearch
        val (project, spec, scope) = ReadAction.computeBlocking<Triple<Project, HonoUrlSearchSpec, SearchScope>?, RuntimeException> {
            if (!target.isValid) return@computeBlocking null
            val proj = target.project
            if (proj.isDisposed) return@computeBlocking null
            val resolved = target.honoPattern()?.let {
                HonoUrlSearchSpec(it.urlPattern, it.rpcMethods, searchUrlReferences = true, skipNativeDuplicates = false, nativeWord = null)
            } ?: target.honoEndpointSearchSpec() ?: return@computeBlocking null
            Triple(proj, resolved, parameters.effectiveSearchScope)
        } ?: return true

        val emittedUrls = ConcurrentHashMap.newKeySet<Pair<String, Int>>()
        if (spec.searchUrlReferences) {
            if (!searchUrlReferences(project, parameters, target, spec, scope, emittedUrls, consumer)) return false
        }
        if (!searchMountedRequestCalls(project, parameters, target, spec, scope, emittedUrls, consumer)) return false
        return searchRpcReferences(project, target, spec, scope, consumer)
    }

    private fun searchMountedRequestCalls(
        project: Project,
        parameters: ReferencesSearch.SearchParameters,
        target: PsiElement,
        spec: HonoUrlSearchSpec,
        scope: SearchScope,
        emittedUrls: MutableSet<Pair<String, Int>>,
        consumer: Processor<in PsiReference>,
    ): Boolean {
        val hasMounted = ReadAction.computeBlocking<Boolean, RuntimeException> {
            if (project.isDisposed || DumbService.isDumb(project) || !HonoFrameworkDetector.isPresent(project)) {
                return@computeBlocking false
            }
            HonoProjectModel.routeGraph(project).endpointsForPath(spec.pattern.template).any { it.mounted }
        }
        if (!hasMounted) return true
        // A mounted sub-router call like `items.request('/99')` does not contain the outer mount prefix word.
        val processor = object : RequestResultProcessor(target) {
            override fun processTextOccurrence(element: PsiElement, offsetInElement: Int, consumer: Processor<in PsiReference>): Boolean {
                val ref = element as? JSReferenceExpression ?: return true
                if (ref.referenceName != "request" || ref.qualifier == null) return true
                val call = ref.parent as? JSCallExpression ?: return true
                if (call.methodExpression != ref) return true
                val firstArg = call.arguments.firstOrNull() as? JSLiteralExpression ?: return true
                return processUrlReferences(project, firstArg, target, spec, emittedUrls, consumer)
            }
        }
        parameters.optimizer.searchWord("request", scope, UsageSearchContext.IN_CODE, true, target, processor)
        return true
    }

    private fun searchUrlReferences(
        project: Project,
        parameters: ReferencesSearch.SearchParameters,
        target: PsiElement,
        spec: HonoUrlSearchSpec,
        scope: SearchScope,
        emittedUrls: MutableSet<Pair<String, Int>>,
        consumer: Processor<in PsiReference>,
    ): Boolean {
        val pattern = spec.pattern
        val anchor = pattern.anchor
        if (anchor != null) {
            val processor = object : RequestResultProcessor(target) {
                override fun processTextOccurrence(element: PsiElement, offsetInElement: Int, consumer: Processor<in PsiReference>) =
                    processUrlReferences(project, element, target, spec, emittedUrls, consumer)
            }
            parameters.optimizer.searchWord(anchor, scope, UsageSearchContext.ANY, true, target, processor)
            return true
        }

        // Without a literal segment (e.g. /:id), there is no word shared by all matching requests.
        fun processTree(root: PsiElement) = PsiTreeUtil.processElements(root) {
            processUrlReferences(project, it, target, spec, emittedUrls, consumer)
        }
        if (scope is LocalSearchScope) {
            return ReadAction.computeBlocking<Boolean, RuntimeException> {
                if (project.isDisposed) return@computeBlocking false
                if (DumbService.isDumb(project)) return@computeBlocking true
                scope.scope.all { !it.isValid || processTree(it) }
            }
        }
        if (scope !is GlobalSearchScope) return true
        val manager = ReadAction.computeBlocking<PsiManager?, RuntimeException> {
            if (project.isDisposed) null else PsiManager.getInstance(project)
        } ?: return false
        for (type in FileTypeRegistry.getInstance().registeredFileTypes) {
            if (type.isBinary) continue
            val files = ReadAction.computeBlocking<Collection<VirtualFile>, RuntimeException> {
                if (project.isDisposed || DumbService.isDumb(project)) emptyList()
                else FileTypeIndex.getFiles(type, scope)
            }
            for (file in files) {
                ProgressManager.checkCanceled()
                val shouldContinue = ReadAction.computeBlocking<Boolean, RuntimeException> {
                    if (project.isDisposed) return@computeBlocking false
                    if (DumbService.isDumb(project) || !file.isValid) return@computeBlocking true
                    manager.findFile(file)?.let(::processTree) ?: true
                }
                if (!shouldContinue) return false
            }
        }
        return true
    }

    private fun processUrlReferences(
        project: Project,
        element: PsiElement,
        target: PsiElement,
        spec: HonoUrlSearchSpec,
        emittedUrls: MutableSet<Pair<String, Int>>,
        consumer: Processor<in PsiReference>,
    ): Boolean {
        ProgressManager.checkCanceled()
        if (!project.isDisposed && !DumbService.isDumb(project) &&
            HonoProjectModel.routeGraph(project).isDeclarationTarget(element)
        ) {
            return true
        }
        val fileKey = element.containingFile?.originalFile?.virtualFile?.url ?: element.containingFile?.name.orEmpty()
        for (ref in element.references) {
            if (ref !is UrlPathReference || !ref.isAtEnd || ref.context.isDeclaration) continue
            val matches = ref.context.resolveRequests.any { request ->
                val method = request.method?.uppercase(Locale.ROOT)
                val methods = spec.rpcMethods
                if (methods != null && method != null && method !in methods &&
                    !(method == "HEAD" && "GET" in methods)
                ) return@any false

                val graph = HonoProjectModel.routeGraph(project)
                val router = graph.requestRouter(request.authorityHint)
                    ?: return@any spec.pattern.matches(request.path)
                // Expand only the matching route through mounts that captured its registration.
                graph.routesFrom(router).any { route ->
                    (methods == null || route.method in methods) &&
                        HonoUrlResolver.pattern(project, route.path).matches(request.path) &&
                        spec.pattern.template in graph.fullPathsFor(router, route)
                }
            }
            if (!matches) continue
            if (spec.skipNativeDuplicates && ref.isReferenceTo(target)) {
                val word = spec.nativeWord ?: ((target as? PomTargetPsiElement)?.target as? PomNamedTarget)?.name
                if (word != null && word in element.text) continue
            }
            val start = element.textRange.startOffset + ref.rangeInElement.startOffset
            if (emittedUrls.add(fileKey to start) && !consumer.process(ref)) return false
        }
        return true
    }

    private fun searchRpcReferences(
        project: Project,
        target: PsiElement,
        spec: HonoUrlSearchSpec,
        scope: SearchScope,
        consumer: Processor<in PsiReference>,
    ): Boolean {
        val targetPath = spec.pattern.template
        val keys = rpcMemberKeys(spec.rpcMethods)
        val emitted = ConcurrentHashMap.newKeySet<Pair<String, Int>>()

        fun emitMatches(file: PsiFile, offsets: Collection<Int>, resolver: HonoClientResolver): Boolean {
            val fileKey = file.originalFile.virtualFile?.url ?: file.name
            val graph = HonoProjectModel.routeGraph(project)
            for (offset in offsets) {
                ProgressManager.checkCanceled()
                val leaf = file.findElementAt(offset) ?: continue
                val access = resolver.terminalAccessAtLeaf(leaf) ?: continue
                if (spec.rpcMethods != null && access.httpMethod != null && access.httpMethod !in spec.rpcMethods) {
                    continue
                }
                val resolved = resolver.resolveRoutes(access.target, access.segments, access.httpMethod, graph)
                val matches = resolved.any { match ->
                    (spec.rpcMethods == null || match.route.method in spec.rpcMethods) &&
                        targetPath in graph.fullPathsFor(match.root, match.route)
                }
                if (!matches) continue
                val absoluteStart = access.anchorElement.textRange.startOffset + access.anchorRange.startOffset
                if (emitted.add(fileKey to absoluteStart)) {
                    val reference = HonoRpcUsageReference(access.anchorElement, access.anchorRange, target)
                    if (!consumer.process(reference)) return false
                }
            }
            return true
        }

        if (scope is LocalSearchScope) {
            return ReadAction.computeBlocking<Boolean, RuntimeException> {
                if (project.isDisposed || DumbService.isDumb(project) || !HonoFrameworkDetector.isPresent(project)) {
                    return@computeBlocking true
                }
                val resolver = HonoClientResolver(project)
                for (element in scope.scope) {
                    if (!element.isValid) continue
                    val file = element.containingFile ?: continue
                    val offsets = HonoClientIndex.collectCandidateOffsets(element, keys).values.flatten().distinct().sorted()
                    if (offsets.isNotEmpty() && !emitMatches(file, offsets, resolver)) return@computeBlocking false
                }
                true
            }
        }
        if (scope !is GlobalSearchScope) return true
        val offsetsByFile = ReadAction.computeBlocking<Map<VirtualFile, MutableSet<Int>>, RuntimeException> {
            if (project.isDisposed || DumbService.isDumb(project) || !HonoFrameworkDetector.isPresent(project)) {
                return@computeBlocking emptyMap()
            }
            val fileIndex = ProjectRootManager.getInstance(project).fileIndex
            val index = FileBasedIndex.getInstance()
            val collected = linkedMapOf<VirtualFile, MutableSet<Int>>()
            for (key in keys) {
                ProgressManager.checkCanceled()
                index.processValues(HonoClientIndex.NAME, key, null, { file, offsets ->
                    ProgressManager.checkCanceled()
                    if (HonoPackageResolver.isContentWorkspaceFile(file, fileIndex)) {
                        collected.getOrPut(file, ::sortedSetOf).addAll(offsets)
                    }
                    true
                }, scope)
            }
            collected
        }
        if (offsetsByFile.isEmpty()) return true
        val manager = ReadAction.computeBlocking<PsiManager?, RuntimeException> {
            if (project.isDisposed) null else PsiManager.getInstance(project)
        } ?: return false
        for ((virtualFile, offsets) in offsetsByFile) {
            ProgressManager.checkCanceled()
            val shouldContinue = ReadAction.computeBlocking<Boolean, RuntimeException> {
                if (project.isDisposed) return@computeBlocking false
                if (DumbService.isDumb(project) || !virtualFile.isValid) return@computeBlocking true
                val file = manager.findFile(virtualFile) ?: return@computeBlocking true
                emitMatches(file, offsets, HonoClientResolver(project))
            }
            if (!shouldContinue) return false
        }
        return true
    }

    private fun rpcMemberKeys(methods: Set<String>?): Set<String> {
        if (methods.isNullOrEmpty()) return HonoSymbols.RPC_TERMINAL_MEMBERS
        return methods.mapTo(linkedSetOf()) { "\$${it.lowercase(Locale.ROOT)}" } + HonoSymbols.RPC_HELPER_MEMBERS
    }
}

private class HonoRpcUsageReference(
    element: PsiElement,
    range: TextRange,
    private val target: PsiElement,
) : PsiReferenceBase<PsiElement>(element, range, true) {
    override fun resolve(): PsiElement = target

    override fun getVariants(): Array<Any> = emptyArray()
}
