package io.github.darleywey.honoendpoints.framework

/**
 * Path joining that matches Hono's `mergePath` in `hono/dist/utils/url.js`.
 *
 * Root `/` does not add a second slash. Explicit trailing slashes and parameter
 * segments are preserved rather than being normalized as generic URLs. A missing
 * base is treated as `/`, matching a Hono instance's default `_basePath`.
 */
object HonoPath {
    fun merge(base: String?, sub: String?, vararg rest: String?): String {
        val mergedSub = if (rest.isEmpty()) {
            sub.orEmpty()
        } else {
            merge(sub, rest.first(), *rest.drop(1).toTypedArray())
        }
        return mergePair(base.orEmpty().ifEmpty { "/" }, mergedSub)
    }

    private fun mergePair(base: String, sub: String): String {
        val prefix = if (base.startsWith("/")) "" else "/"
        val extra = if (sub == "/") {
            ""
        } else {
            val separator = if (base.endsWith("/")) "" else "/"
            val suffix = if (sub.startsWith("/")) sub.drop(1) else sub
            "$separator$suffix"
        }
        return "$prefix$base$extra"
    }

    /** Python Web Structure keeps the common suffix beginning at a whole path segment. */
    fun commonPathMasked(paths: Collection<String>): String {
        val unique = paths.distinct()
        return when (unique.size) {
            0 -> "/"
            1 -> unique.single()
            else -> "/.../" + unique.reduce(String::commonSuffixWith).substringAfter("/", "")
        }
    }

    fun parameterNames(path: String): List<String> =
        path.split('/').mapNotNull { segment ->
            when {
                segment.startsWith(":") && segment.length > 1 ->
                    segment.drop(1).takeWhile { it != '{' && it != '?' }.ifEmpty { null }
                segment == "*" -> "*"
                segment.startsWith("*") && segment.length > 1 -> segment.drop(1)
                else -> null
            }
        }

    fun toOpenApiPath(path: String): String =
        path.split('/').joinToString("/") { segment ->
            when {
                segment.startsWith(":") && segment.length > 1 ->
                    "{${segment.drop(1).takeWhile { it != '{' && it != '?' }}}"
                segment == "*" -> "{*}"
                segment.startsWith("*") && segment.length > 1 -> "{${segment.drop(1)}}"
                else -> segment
            }
        }

    /** Matches Hono's `PathToChain` in `hono/client`: strips leading `/`, splits on `/`, maps trailing empty segment to `index`. */
    fun toRpcSegments(path: String): List<String> {
        val parts = path.trimStart('/').split('/')
        return if (parts.last().isEmpty()) parts.dropLast(1) + "index" else parts
    }
}
