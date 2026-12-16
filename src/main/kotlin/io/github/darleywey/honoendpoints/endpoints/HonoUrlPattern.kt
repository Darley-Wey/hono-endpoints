package io.github.darleywey.honoendpoints.endpoints

import com.intellij.microservices.url.UrlPath
import com.intellij.microservices.url.UrlPath.PathSegment
import com.intellij.openapi.progress.ProgressManager
import java.util.regex.PatternSyntaxException

/**
 * Parses a Hono route template into IntelliJ [UrlPath] variants while enforcing Hono's
 * optional-parameter prefix rules, wildcard depth, and braced parameter regex constraints.
 */
internal class HonoUrlPattern(val template: String) {
    val variants: List<UrlPath> = routeVariants(template)
    val path: UrlPath = variants.last()
    val dynamic: Boolean = path.segments.any { it !is PathSegment.Exact }

    // Only literals in the shortest registered prefix occur in every matching request.
    val anchor: String? = variants.first().segments.mapNotNull { it.valueIfExact }
        .filter { value -> value.any(Char::isLetterOrDigit) }.maxByOrNull { it.length }

    // The platform's URL compatibility check accepts every concrete value for a Variable.
    private val concretePatterns: List<Regex>? = if (!dynamic) null else try {
        variants.map(::concretePattern)
    } catch (_: PatternSyntaxException) {
        null
    }

    fun matches(candidate: UrlPath): Boolean = matchingVariant(candidate) != null

    fun matchingVariant(candidate: UrlPath): UrlPath? {
        val concrete = concretePatterns
        if (concrete == null || candidate.segments.any { it !is PathSegment.Exact }) {
            val depth = candidate.nonEmptySegmentCount()
            val trailingUndefined = candidate.hasTrailingUndefined()
            fun matchesPartial(variant: UrlPath): Boolean {
                if (trailingUndefined && !variant.hasTrailingUndefined() && variant.nonEmptySegmentCount() < depth) {
                    return false
                }
                return variant.isCompatibleWith(candidate)
            }
            return variants.firstOrNull { it.nonEmptySegmentCount() == depth && matchesPartial(it) }
                ?: variants.firstOrNull(::matchesPartial)
        }
        val value = "/" + candidate.getPresentation().removePrefix("/")
        val index = concrete.indexOfFirst { matchesSafely(it, value) }
        return if (index >= 0) variants[index] else null
    }

    companion object {
        private const val MAX_REGEX_OPS = 100_000

        private fun matchesSafely(regex: Regex, value: String): Boolean = try {
            regex.matches(BoundedCharSequence(value, intArrayOf(MAX_REGEX_OPS)))
        } catch (_: RegexBudgetExceededException) {
            false
        } catch (_: StackOverflowError) {
            false
        }

        private class RegexBudgetExceededException : RuntimeException(null, null, false, false)

        private class BoundedCharSequence(
            private val delegate: CharSequence,
            private val remaining: IntArray,
        ) : CharSequence {
            override val length: Int get() = delegate.length

            override fun get(index: Int): Char {
                val left = --remaining[0]
                if ((left and 0x3FF) == 0) ProgressManager.checkCanceled()
                if (left < 0) throw RegexBudgetExceededException()
                return delegate[index]
            }

            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
                BoundedCharSequence(delegate.subSequence(startIndex, endIndex), remaining)

            override fun toString(): String = delegate.toString()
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
}

internal fun UrlPath.nonEmptySegmentCount(): Int = segments.count { it.valueIfExact != "" }

internal fun UrlPath.hasTrailingUndefined(): Boolean = segments.lastOrNull() is PathSegment.Undefined
