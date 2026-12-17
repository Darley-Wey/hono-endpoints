package io.github.darleywey.honoendpoints.framework

import java.util.Locale

/**
 * Framework-level Hono facts that do not depend on PSI.
 *
 * `basePath` returns a new view that shares the original route table. `route(prefix, child)`
 * copies the child's then-registered routes onto the parent and returns the parent view.
 */
object HonoSymbols {
    val SOURCE_EXTENSIONS = setOf("js", "jsx", "mjs", "cjs", "ts", "tsx", "mts", "cts")
    val DECLARATION_SUFFIXES = listOf(".d.ts", ".d.mts", ".d.cts")
    val HTTP_METHODS = setOf("get", "post", "put", "patch", "delete", "options", "head")
    val RPC_HELPER_MEMBERS = setOf("\$url", "\$path")
    val RPC_TERMINAL_MEMBERS: Set<String> = HTTP_METHODS.mapTo(linkedSetOf()) { "\$$it" } + RPC_HELPER_MEMBERS

    /** Supported methods that leave the prefix of subsequent routes unchanged. */
    val TRANSPARENT_CHAIN_METHODS = HTTP_METHODS + setOf("all", "on", "route", "use", "notFound", "onError")

    fun isHonoModule(specifier: String?): Boolean = specifier != null && (
        specifier == "hono" || specifier.startsWith("hono/") ||
            specifier == "jsr:@hono/hono" || specifier.startsWith("jsr:@hono/hono/")
        )

    fun isHonoClientModule(specifier: String?): Boolean =
        specifier != null && isHonoModule(specifier) && (specifier.endsWith("/client") || "/client/" in specifier)

    fun isHonoTestingModule(specifier: String?): Boolean =
        specifier != null && isHonoModule(specifier) && (specifier.endsWith("/testing") || "/testing/" in specifier)

    fun isDeclarationFileName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return DECLARATION_SUFFIXES.any(lower::endsWith)
    }

    fun isHttpMethod(method: String?): Boolean = method in HTTP_METHODS

    fun rpcHttpMethod(memberName: String?): String? {
        if (memberName == null || !memberName.startsWith('$')) return null
        val method = memberName.drop(1)
        return if (method in HTTP_METHODS) method.uppercase(Locale.ROOT) else null
    }

    fun isRpcTerminalMember(memberName: String?): Boolean = memberName in RPC_TERMINAL_MEMBERS

    fun isTransparentChainMethod(method: String?): Boolean = method in TRANSPARENT_CHAIN_METHODS

    fun unquote(value: String?): String? {
        if (value == null || value.length < 2) return value
        val first = value.first()
        return if ((first == '\'' || first == '"' || first == '`') && first == value.last()) {
            value.substring(1, value.length - 1)
        } else {
            value
        }
    }
}
