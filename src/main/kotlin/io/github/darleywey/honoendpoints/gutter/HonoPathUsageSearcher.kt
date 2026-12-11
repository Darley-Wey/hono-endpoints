package io.github.darleywey.honoendpoints.gutter

import com.intellij.find.findUsages.FindUsagesHandler
import com.intellij.find.findUsages.FindUsagesHandlerFactory
import com.intellij.microservices.url.Authority
import com.intellij.microservices.url.UrlPath
import com.intellij.microservices.url.UrlPath.PathSegment
import com.intellij.microservices.url.UrlTargetInfo
import com.intellij.microservices.url.references.UrlPathReference
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.pom.PomNamedTarget
import com.intellij.pom.PomTargetPsiElement
import com.intellij.pom.references.PomService
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiReference
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.RequestResultProcessor
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import com.intellij.util.QueryExecutor
import java.util.regex.PatternSyntaxException

private class HonoUsagePattern(private val template: String) : PomNamedTarget {
    override fun getName() = template
    override fun isValid() = true

    private val variants = routeVariants(template)
    val path = variants.last()
    val dynamic = path.segments.any { it !is PathSegment.Exact }
    // Only literals in the shortest registered prefix occur in every matching request.
    val anchor = variants.first().segments.mapNotNull { it.valueIfExact }
        .filter { value -> value.any(Char::isLetterOrDigit) }.maxByOrNull { it.length }

    // The platform's URL compatibility check accepts every concrete value for a Variable.
    private val concretePatterns = if (!dynamic) null else try {
        variants.map(::concretePattern)
    } catch (_: PatternSyntaxException) {
        null
    }

    fun matches(candidate: UrlPath): Boolean {
        if (concretePatterns == null || candidate.segments.any { it !is PathSegment.Exact }) {
            return variants.any { it.isCompatibleWith(candidate) }
        }
        val value = "/" + candidate.getPresentation().removePrefix("/")
        return concretePatterns.any { it.matches(value) }
    }

    private fun routeVariants(template: String): List<UrlPath> {
        val parts = splitRoute(template)
        val lengths = sortedSetOf(parts.size)
        if (template.endsWith('?')) {
            // Hono registers the prefix before and after each optional parameter.
            for ((index, part) in parts.withIndex()) {
                if (part.startsWith(':') && part.endsWith('?')) {
                    lengths.add(index)
                    lengths.add(index + 1)
                }
            }
        }
        return lengths.map { length ->
            UrlPath((0 until length).map { index -> parseSegment(parts[index], index == length - 1) })
        }
    }

    private fun parseSegment(part: String, isLast: Boolean): PathSegment {
        if (part == "*") return if (isLast) PathSegment.Undefined else PathSegment.Variable(null, null)
        if (!part.startsWith(':') || part.length == 1) return PathSegment.Exact(part)
        val parameter = part.drop(1).removeSuffix("?")
        val name = parameter.substringBefore('{')
        val constraint = parameter.substringAfter('{', "").removeSuffix("}").ifEmpty { null }
        return PathSegment.Variable(name, constraint)
    }

    private fun concretePattern(variant: UrlPath): Regex {
        val expression = variant.segments.drop(1).joinToString("") { segment ->
            when (segment) {
                is PathSegment.Exact -> "/" + Regex.escape(segment.value)
                is PathSegment.Variable -> "/(?:${segment.regex ?: "[^/]+"})"
                else -> "(?:/.*)?"
            }
        }
        return Regex(expression.ifEmpty { "/" })
    }

    /** A Hono parameter constraint can itself contain slashes, e.g. /:file{.+/.+}. */
    private fun splitRoute(template: String): List<String> = buildList {
        var start = 0
        var braces = 0
        var escaped = false
        for ((index, char) in template.withIndex()) {
            when {
                escaped -> escaped = false
                char == '\\' && braces > 0 -> escaped = true
                char == '{' && (braces > 0 || template.getOrNull(start) == ':') -> braces++
                char == '}' && braces > 0 -> braces--
                char == '/' && braces == 0 -> {
                    add(template.substring(start, index))
                    start = index + 1
                }
            }
        }
        add(template.substring(start))
    }
}

internal fun honoUsageTarget(project: Project, fullPath: String): PsiElement? {
    val pattern = HonoUsagePattern(fullPath)
    // Use a dedicated POM target so native, unconstrained variable matches cannot add false positives.
    if (pattern.dynamic) return PomService.convertToPsi(project, pattern)
    val info = object : UrlTargetInfo {
        override val path = pattern.path
        override val schemes = emptyList<String>()
        override val authorities = emptyList<Authority>()
        override fun resolveToPsiElement(): PsiElement? = null
    }
    return UrlPathReference.createSearchableElement(project, info)
}

private fun PsiElement.honoPattern() = (this as? PomTargetPsiElement)?.target as? HonoUsagePattern

class HonoPathUsagesHandlerFactory : FindUsagesHandlerFactory() {
    override fun canFindUsages(element: PsiElement) = element.honoPattern() != null

    override fun createFindUsagesHandler(element: PsiElement, forHighlightUsages: Boolean): FindUsagesHandler =
        object : FindUsagesHandler(element) {}
}

/** Native word searches cannot locate a concrete final segment by its parameter name. */
class HonoPathUsageSearcher : QueryExecutor<PsiReference, ReferencesSearch.SearchParameters> {
    override fun execute(parameters: ReferencesSearch.SearchParameters, consumer: Processor<in PsiReference>): Boolean {
        val target = parameters.elementToSearch
        val path = target.honoPattern() ?: return true
        val scope = parameters.effectiveSearchScope
        val anchor = path.anchor
        if (anchor != null) {
            val processor = object : RequestResultProcessor(target) {
                override fun processTextOccurrence(element: PsiElement, offsetInElement: Int, consumer: Processor<in PsiReference>) =
                    processReferences(element, path, consumer)
            }
            parameters.optimizer.searchWord(anchor, scope, UsageSearchContext.ANY, true, target, processor)
            return true
        }

        // Without a literal segment (e.g. /:id), there is no word shared by all matching requests.
        fun processTree(root: PsiElement) = PsiTreeUtil.processElements(root) { processReferences(it, path, consumer) }
        if (scope is LocalSearchScope) {
            return ReadAction.computeBlocking<Boolean, RuntimeException> { scope.scope.all(::processTree) }
        }
        if (scope !is GlobalSearchScope) return true
        val manager = PsiManager.getInstance(target.project)
        for (type in FileTypeRegistry.getInstance().registeredFileTypes) {
            if (type.isBinary) continue
            for (file in FileTypeIndex.getFiles(type, scope)) {
                ProgressManager.checkCanceled()
                val shouldContinue = ReadAction.computeBlocking<Boolean, RuntimeException> {
                    manager.findFile(file)?.let(::processTree) ?: true
                }
                if (!shouldContinue) return false
            }
        }
        return true
    }

    private fun processReferences(element: PsiElement, path: HonoUsagePattern, consumer: Processor<in PsiReference>): Boolean {
        ProgressManager.checkCanceled()
        for (ref in element.references) {
            if (ref !is UrlPathReference || !ref.isAtEnd || ref.context.isDeclaration) continue
            if (ref.context.resolveRequests.any { path.matches(it.path) } && !consumer.process(ref)) return false
        }
        return true
    }
}
