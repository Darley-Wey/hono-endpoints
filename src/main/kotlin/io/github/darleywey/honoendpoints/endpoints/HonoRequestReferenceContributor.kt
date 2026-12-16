package io.github.darleywey.honoendpoints.endpoints

import com.intellij.lang.javascript.psi.JSArgumentList
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.lang.javascript.psi.JSNewExpression
import com.intellij.lang.javascript.psi.JSObjectLiteralExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSSpreadExpression
import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.microservices.url.HTTP_SCHEMES
import com.intellij.microservices.url.UrlPath
import com.intellij.microservices.url.references.UrlPathContext
import com.intellij.microservices.url.references.UrlPathReferenceInjector
import com.intellij.microservices.url.references.UrlPksParser
import com.intellij.microservices.url.references.UrlSegmentReferenceTarget
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.util.TextRange
import com.intellij.patterns.PlatformPatterns
import com.intellij.pom.PomTargetPsiElement
import com.intellij.psi.ElementManipulators
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiReferenceContributor
import com.intellij.psi.PsiReferenceProvider
import com.intellij.psi.PsiReferenceRegistrar
import com.intellij.psi.util.PartiallyKnownString
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.StringEntry
import com.intellij.util.ProcessingContext
import io.github.darleywey.honoendpoints.analysis.HonoRouterResolver
import io.github.darleywey.honoendpoints.framework.HonoFrameworkDetector
import io.github.darleywey.honoendpoints.gutter.HonoUsagePattern
import io.github.darleywey.honoendpoints.project.HonoProjectModel
import java.util.Locale

/** Injects URL path references into `app.request(input, init?)` calls on resolved Hono routers. */
class HonoRequestReferenceContributor : PsiReferenceContributor() {
    override fun registerReferenceProviders(registrar: PsiReferenceRegistrar) {
        registrar.registerReferenceProvider(
            PlatformPatterns.psiElement(JSLiteralExpression::class.java).withParent(JSArgumentList::class.java),
            HonoRequestReferenceProvider(),
        )
    }
}

private class HonoRequestReferenceProvider : PsiReferenceProvider() {
    private val injector = UrlPathReferenceInjector.forPartialStringFrom(UrlPksParser()) { element: JSLiteralExpression ->
        toPartiallyKnownString(element) ?: PartiallyKnownString(emptyList())
    }

    override fun acceptsTarget(target: PsiElement): Boolean =
        target is UrlSegmentReferenceTarget || (target as? PomTargetPsiElement)?.target is HonoUsagePattern

    override fun getReferencesByElement(element: PsiElement, context: ProcessingContext): Array<PsiReference> {
        val literal = element as? JSLiteralExpression ?: return PsiReference.EMPTY_ARRAY
        val arguments = literal.parent as? JSArgumentList ?: return PsiReference.EMPTY_ARRAY
        val call = arguments.parent as? JSCallExpression ?: return PsiReference.EMPTY_ARRAY
        if (call is JSNewExpression || call.argumentList != arguments) return PsiReference.EMPTY_ARRAY
        val methodRef = call.methodExpression as? JSReferenceExpression ?: return PsiReference.EMPTY_ARRAY
        if (methodRef.referenceName != "request") return PsiReference.EMPTY_ARRAY
        val qualifier = methodRef.qualifier ?: return PsiReference.EMPTY_ARRAY
        if (arguments.arguments.firstOrNull() != literal) return PsiReference.EMPTY_ARRAY

        val project = call.project
        if (project.isDisposed || DumbService.isDumb(project) || !HonoFrameworkDetector.isPresent(project)) {
            return PsiReference.EMPTY_ARRAY
        }
        val pks = toPartiallyKnownString(literal) ?: return PsiReference.EMPTY_ARRAY
        if (!hasKnownPathText(pks)) return PsiReference.EMPTY_ARRAY
        val hasScheme = hasHttpScheme(pks)
        if (!hasScheme && !startsLikeRelativePath(pks)) return PsiReference.EMPTY_ARRAY
        val router = HonoRouterResolver().router(qualifier) ?: return PsiReference.EMPTY_ARRAY
        val graph = HonoProjectModel.routeGraph(project)
        if (!graph.containsRouter(router)) return PsiReference.EMPTY_ARRAY

        val prefixes = graph.mounts.placementsFor(router).map { it.prefix }.distinct()
        val method = requestMethod(call.arguments.getOrNull(1))
        if (hasScheme) {
            if (prefixes != listOf("/")) {
                // Full URL calls on a mounted sub-router still dispatch against that router's own root.
                return buildPrefixedFullUrlReferences(literal, pks, prefixes, method)
            }
            val fullInjector = UrlPathReferenceInjector.forPartialStringFrom(UrlPksParser()) { _: JSLiteralExpression -> pks }
                .withDefaultRootContextProviderFactory { UrlPathContext.supportingSchemes(HTTP_SCHEMES, method) }
            return fullInjector.buildFullUrlReference(literal, literal)
        }
        val base = buildRootContext(prefixes, method)
        return injector.buildReferences(literal).withRootContextProvider(base).forPsiElement(literal)
    }

    private fun buildPrefixedFullUrlReferences(
        literal: JSLiteralExpression,
        pks: PartiallyKnownString,
        prefixes: List<String>,
        method: String?,
    ): Array<PsiReference> {
        val head = pks.segments.firstOrNull() as? StringEntry.Known ?: return PsiReference.EMPTY_ARRAY
        val schemeEnd = head.value.indexOf("://")
        if (schemeEnd < 0) return PsiReference.EMPTY_ARRAY
        val queryOrHash = head.value.indexOfAny(charArrayOf('?', '#'), startIndex = schemeEnd + 3)
        val pathStart = head.value.indexOf('/', schemeEnd + 3)
        if (pathStart < 0 || (queryOrHash in 0 until pathStart)) return PsiReference.EMPTY_ARRAY
        val tail = StringEntry.Known(
            head.value.substring(pathStart),
            head.sourcePsi,
            TextRange(head.range.startOffset + pathStart, head.range.endOffset),
        )
        val pathEntries = listOf(tail) + pks.segments.drop(1)
        val pathPks = PartiallyKnownString(pathEntries)
        val subInjector = UrlPathReferenceInjector.forPartialStringFrom(UrlPksParser()) { _: JSLiteralExpression -> pathPks }
        return subInjector.buildReferences(literal).withRootContextProvider(buildRootContext(prefixes, method))
            .forPsiElement(literal)
    }

    private fun buildRootContext(prefixes: List<String>, method: String?): UrlPathContext {
        val base = UrlPathContext.supportingSchemes(HTTP_SCHEMES, method)
        if (prefixes.isEmpty() || prefixes == listOf("/")) return base
        val urlPaths = prefixes.map { prefix ->
            val trimmed = prefix.trimEnd('/')
            if (trimmed.isEmpty()) UrlPath.EMPTY else UrlPath.fromExactString(trimmed)
        }.distinct()
        return base.withPaths(urlPaths)
    }

    private fun hasKnownPathText(pks: PartiallyKnownString): Boolean {
        for (segment in pks.segments) {
            val known = (segment as? StringEntry.Known)?.value ?: continue
            val beforeQuery = known.substringBefore('?').substringBefore('#')
            if (beforeQuery.isNotEmpty()) return true
            if ('?' in known || '#' in known) return false
        }
        return false
    }

    private fun hasHttpScheme(pks: PartiallyKnownString): Boolean {
        val head = (pks.segments.firstOrNull() as? StringEntry.Known)?.value ?: return false
        return head.startsWith("http://", ignoreCase = true) || head.startsWith("https://", ignoreCase = true)
    }

    private fun startsLikeRelativePath(pks: PartiallyKnownString): Boolean {
        val first = pks.segments.firstOrNull() ?: return true
        val head = (first as? StringEntry.Known)?.value ?: return true
        return head.isEmpty() || head.startsWith("/")
    }

    private fun requestMethod(init: JSExpression?): String? {
        if (init == null) return "GET"
        val obj = init as? JSObjectLiteralExpression ?: return null
        val prop = obj.findProperty("method")
            ?: return if (PsiTreeUtil.getChildOfType(obj, JSSpreadExpression::class.java) != null) null else "GET"
        val value = (prop.value as? JSLiteralExpression)?.stringValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return value.uppercase(Locale.ROOT)
    }

    private fun toPartiallyKnownString(literal: JSLiteralExpression): PartiallyKnownString? {
        if (literal is JSStringTemplateExpression) {
            val text = literal.text
            val ranges = literal.stringRangesWithEmpty
            if (ranges.isEmpty()) return null
            val entries = mutableListOf<StringEntry>()
            for ((index, range) in ranges.withIndex()) {
                if (index > 0) {
                    val prevEnd = ranges[index - 1].endOffset
                    if (range.startOffset > prevEnd) {
                        entries += StringEntry.Unknown(literal, TextRange(prevEnd, range.startOffset))
                    }
                }
                if (!range.isEmpty) {
                    entries += StringEntry.Known(range.substring(text), literal, range)
                }
            }
            return if (entries.isEmpty()) null else PartiallyKnownString(entries)
        }
        val value = literal.stringValue ?: return null
        val range = ElementManipulators.getValueTextRange(literal)
        return PartiallyKnownString(listOf(StringEntry.Known(value, literal, range)))
    }
}
