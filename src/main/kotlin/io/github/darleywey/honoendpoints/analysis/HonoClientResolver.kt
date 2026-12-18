package io.github.darleywey.honoendpoints.analysis

import com.intellij.lang.ecmascript6.psi.ES6ExportDefaultAssignment
import com.intellij.lang.ecmascript6.psi.ES6ExportSpecifier
import com.intellij.lang.ecmascript6.psi.ES6ImportSpecifier
import com.intellij.lang.ecmascript6.psi.ES6ImportSpecifierAlias
import com.intellij.lang.ecmascript6.psi.ES6ImportedBinding
import com.intellij.lang.javascript.frameworks.commonjs.CommonJSUtil
import com.intellij.lang.javascript.psi.JSAssignmentExpression
import com.intellij.lang.javascript.psi.JSBlockStatement
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSDefinitionExpression
import com.intellij.lang.javascript.psi.JSDestructuringElement
import com.intellij.lang.javascript.psi.JSDestructuringObject
import com.intellij.lang.javascript.psi.JSDestructuringProperty
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSField
import com.intellij.lang.javascript.psi.JSFieldVariable
import com.intellij.lang.javascript.psi.JSFunction
import com.intellij.lang.javascript.psi.JSIndexedPropertyAccessExpression
import com.intellij.lang.javascript.psi.JSNewExpression
import com.intellij.lang.javascript.psi.JSParameter
import com.intellij.lang.javascript.psi.JSParenthesizedExpression
import com.intellij.lang.javascript.psi.JSProperty
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSReturnStatement
import com.intellij.lang.javascript.psi.JSSpreadExpression
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.lang.javascript.psi.TypeScriptExpressionWithTypeArguments
import com.intellij.lang.javascript.psi.TypeScriptSatisfiesExpression
import com.intellij.lang.javascript.psi.ecma6.JSTypeDeclaration
import com.intellij.lang.javascript.psi.ecma6.TypeScriptCastExpression
import com.intellij.lang.javascript.psi.ecma6.TypeScriptConditionalType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptFunctionType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptIndexedAccessType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptMappedType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptMappedTypeParameter
import com.intellij.lang.javascript.psi.ecma6.TypeScriptNotNullExpression
import com.intellij.lang.javascript.psi.ecma6.TypeScriptParenthesizedType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptPropertySignature
import com.intellij.lang.javascript.psi.ecma6.TypeScriptSingleType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeAlias
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeArgumentList
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeArgumentsListOwner
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeParameter
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeParameterListOwner
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeofType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptUnionOrIntersectionType
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.PsiTreeUtil
import io.github.darleywey.honoendpoints.framework.HonoPath
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import io.github.darleywey.honoendpoints.model.HonoRouteGraph
import io.github.darleywey.honoendpoints.model.HonoRouter
import io.github.darleywey.honoendpoints.model.HonoRouterRoute
import io.github.darleywey.honoendpoints.project.HonoProjectModel
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

internal sealed interface HonoClientTarget {
    data class Router(val router: HonoRouter) : HonoClientTarget
    data class Package(val packageRoot: VirtualFile, val schemaPaths: Set<String> = emptySet()) : HonoClientTarget
}

/** A Hono RPC client expression or type narrowed by static path segments. */
internal data class HonoClientView(
    val target: HonoClientTarget,
    val segments: List<String> = emptyList(),
)

/** A resolved terminal RPC member (`$get`..`$head`, `$path`, `$url`) on a Hono client chain. */
internal data class HonoRpcAccess(
    val target: HonoClientTarget,
    val segments: List<String>,
    val httpMethod: String?,
    val anchorElement: PsiElement,
    val anchorRange: TextRange,
)

internal data class HonoResolvedRpcRoute(
    val root: HonoRouter,
    val route: HonoRouterRoute,
)

/** Captured AST node paired with its lexical binding environment and active `visiting` snapshot. */
internal class Scoped<T>(
    val value: T,
    val scope: ClientScope,
    val visitingSnapshot: Set<PsiElement>,
)

internal class ResolvedParam(
    val expression: Scoped<JSExpression>,
) {
    private var computed = false
    private var cached: HonoClientView? = null

    fun resolve(resolver: HonoClientResolver): HonoClientView? {
        if (computed) return cached
        return resolver.runWithoutCachingCycles(store = { value ->
            cached = value
            computed = true
        }) {
            resolver.inCapturedScope(expression) {
                resolver.clientView(expression.value, expression.scope)
            }
        }
    }
}

internal data class ClientScope(
    val typeArgs: Map<PsiElement, Scoped<JSTypeDeclaration>> = emptyMap(),
    val params: Map<PsiElement, ResolvedParam> = emptyMap(),
) {
    val isEmpty: Boolean get() = typeArgs.isEmpty() && params.isEmpty()

    companion object {
        val EMPTY = ClientScope()
    }
}

/**
 * Resolves `hc<AppType>`, `testClient(app)`, `hcWithType`, and typed `Proxy` / `AppClient`
 * wrappers to their backing Hono router or workspace package.
 */
internal class HonoClientResolver(private val project: Project) {
    internal val routerResolver = HonoRouterResolver()
    private val appTypeResolver = HonoAppTypeResolver(project, this)
    private val typeShapeResolver = HonoClientTypeShapeResolver(project, this)
    private val exprCache = IdentityHashMap<JSExpression, HonoClientView?>()
    private val typeCache = IdentityHashMap<PsiElement, HonoClientView?>()
    private val routesBySegmentsCache = hashMapOf<HonoRouter, Map<List<String>, List<HonoRouterRoute>>>()
    private var visiting: MutableSet<PsiElement> = identitySet()
    private var depth = 0
    private var cycleHit = false

    /** Resolves a terminal RPC access (`$get`..`$head`, `$path`, `$url`) anchored at [leaf]. */
    fun terminalAccessAtLeaf(leaf: PsiElement): HonoRpcAccess? {
        ProgressManager.checkCanceled()
        return HonoClientLeafAccess.parse(leaf)?.let(::terminalAccess)
    }

    internal fun terminalAccess(parsed: HonoClientLeafAccess): HonoRpcAccess? {
        if (!HonoSymbols.isRpcTerminalMember(parsed.key)) return null
        val base = when (parsed) {
            is HonoClientLeafAccess.Reference -> clientView(parsed.reference.qualifier)
            is HonoClientLeafAccess.Indexed -> clientView(parsed.indexed.qualifier)
            is HonoClientLeafAccess.IndexedType -> clientViewFromType(parsed.indexedType.ownerTypeElement)
            is HonoClientLeafAccess.Destructuring -> destructuringObjectView(parsed.property.parent as? JSDestructuringObject, ClientScope.EMPTY)
        } ?: return null
        val (anchor, range) = parsed.anchor()
        return HonoRpcAccess(base.target, base.segments, HonoSymbols.rpcHttpMethod(parsed.key), anchor, range)
    }

    /** Resolves a qualified path segment (e.g. `users` or `':id'`) for Go to Declaration without hijacking client variables. */
    internal fun segmentAccess(parsed: HonoClientLeafAccess): Pair<HonoClientView, String?>? {
        if (HonoSymbols.isRpcTerminalMember(parsed.key)) return null
        return when (parsed) {
            is HonoClientLeafAccess.Reference -> {
                val base = clientView(parsed.reference.qualifier) ?: return null
                base.copy(segments = base.segments + parsed.key) to followingTerminalMethod(parsed.reference)
            }
            is HonoClientLeafAccess.Indexed -> {
                val base = clientView(parsed.indexed.qualifier) ?: return null
                base.copy(segments = base.segments + parsed.key) to followingTerminalMethod(parsed.indexed)
            }
            is HonoClientLeafAccess.IndexedType -> {
                val base = clientViewFromType(parsed.indexedType.ownerTypeElement) ?: return null
                base.copy(segments = base.segments + parsed.key) to followingTerminalMethodInType(parsed.indexedType)
            }
            is HonoClientLeafAccess.Destructuring -> null
        }
    }

    fun resolveRoutes(
        target: HonoClientTarget,
        segments: List<String>,
        httpMethod: String?,
        graph: HonoRouteGraph,
    ): List<HonoResolvedRpcRoute> = when (target) {
        is HonoClientTarget.Router -> matchRouterRoutes(target.router, segments, httpMethod, graph)
        is HonoClientTarget.Package -> matchPackageRoutes(target.packageRoot, target.schemaPaths, segments, httpMethod, graph)
    }

    private fun matchRouterRoutes(
        router: HonoRouter,
        segments: List<String>,
        httpMethod: String?,
        graph: HonoRouteGraph,
    ): List<HonoResolvedRpcRoute> {
        val bySegments = routesBySegmentsCache.getOrPut(router) {
            graph.routesFrom(router).groupBy { HonoPath.toRpcSegments(it.path) }
        }
        return bySegments[segments].orEmpty().mapNotNull { route ->
            ProgressManager.checkCanceled()
            if (httpMethod != null && route.method != httpMethod) return@mapNotNull null
            HonoResolvedRpcRoute(router, route)
        }
    }

    private fun matchPackageRoutes(
        packageRoot: VirtualFile,
        schemaPaths: Set<String>,
        segments: List<String>,
        httpMethod: String?,
        graph: HonoRouteGraph,
    ): List<HonoResolvedRpcRoute> {
        val routers = graph.rootRoutersIn(packageRoot).ifEmpty { graph.routersIn(packageRoot) }
        if (routers.isEmpty()) return emptyList()
        val scopedRouters = if (schemaPaths.isNotEmpty() && routers.size > 1) {
            val scored = routers.map { router ->
                val paths = graph.routesFrom(router).mapTo(hashSetOf()) { it.path }
                router to paths.count { it in schemaPaths }
            }
            val best = scored.maxOf { it.second }
            if (best > 0) scored.filter { it.second == best }.map { it.first } else routers
        } else {
            routers
        }
        val seen = linkedMapOf<Triple<String, String, PsiElement>, HonoResolvedRpcRoute>()
        for (router in scopedRouters) {
            for (match in matchRouterRoutes(router, segments, httpMethod, graph)) {
                seen.putIfAbsent(Triple(match.route.method, match.route.path, match.route.source), match)
            }
        }
        return seen.values.toList()
    }

    internal fun <T> withVisiting(element: PsiElement, block: () -> T?): T? {
        ProgressManager.checkCanceled()
        if (depth >= MAX_DEPTH || !visiting.add(element)) {
            cycleHit = true
            return null
        }
        depth++
        return try {
            block()
        } finally {
            depth--
            visiting.remove(element)
        }
    }

    internal fun <T> runWithoutCachingCycles(store: ((T?) -> Unit)?, block: () -> T?): T? {
        val previousCycle = cycleHit
        cycleHit = false
        var sawCycle = false
        val result = try {
            block()
        } finally {
            sawCycle = cycleHit
            cycleHit = previousCycle || sawCycle
        }
        if (!sawCycle) store?.invoke(result)
        return result
    }

    private fun withExportedCache(element: PsiElement, cacheable: Boolean, block: () -> HonoClientView?): HonoClientView? {
        if (cacheable) cachedExportedClientView(element)?.let { return it.orElse(null) }
        val store: ((HonoClientView?) -> Unit)? = if (cacheable) {
            { storeExportedClientView(element, it) }
        } else {
            null
        }
        return runWithoutCachingCycles(store, block)
    }

    internal fun <K : PsiElement, V> memoized(
        cache: IdentityHashMap<K, V?>,
        key: K,
        scope: ClientScope,
        block: () -> V?,
    ): V? {
        ProgressManager.checkCanceled()
        if (scope.isEmpty && cache.containsKey(key)) return cache[key]
        val store: ((V?) -> Unit)? = if (scope.isEmpty) {
            { cache[key] = it }
        } else {
            null
        }
        return runWithoutCachingCycles(store) { withVisiting(key, block) }
    }

    internal fun <T> inCapturedScope(scoped: Scoped<*>, block: () -> T?): T? {
        ProgressManager.checkCanceled()
        if (depth >= MAX_DEPTH) {
            cycleHit = true
            return null
        }
        val saved = visiting
        val restored = identitySet()
        restored.addAll(scoped.visitingSnapshot)
        visiting = restored
        depth++
        return try {
            block()
        } finally {
            depth--
            visiting = saved
        }
    }

    private fun snapshotVisiting(): Set<PsiElement> {
        if (visiting.isEmpty()) return emptySet()
        val copy = identitySet()
        copy.addAll(visiting)
        return copy
    }

    internal fun clientView(expression: JSExpression?, scope: ClientScope = ClientScope.EMPTY): HonoClientView? {
        if (expression == null) return null
        return memoized(exprCache, expression, scope) {
            computeClientView(expression, scope)
        }
    }

    private fun computeClientView(expression: JSExpression, scope: ClientScope): HonoClientView? = when (expression) {
        is JSParenthesizedExpression -> clientView(expression.innerExpression, scope)
        is TypeScriptNotNullExpression -> clientView(expression.expression, scope)
        is TypeScriptCastExpression ->
            clientViewFromType(expression.type, scope) ?: clientView(expression.expression, scope)
        is TypeScriptSatisfiesExpression ->
            clientViewFromType(expression.type, scope) ?: clientView(expression.expression, scope)
        is TypeScriptExpressionWithTypeArguments -> clientView(expression.expression, scope)
        is JSNewExpression -> if (isGlobalProxy(expression.methodExpression)) {
            clientView(expression.arguments.firstOrNull(), scope)
        } else {
            null
        }
        is JSCallExpression -> resolveCallClientView(expression, scope)
        is JSReferenceExpression -> resolveReferenceClientView(expression, scope)
        is JSIndexedPropertyAccessExpression ->
            clientView(expression.qualifier, scope)?.appendSegment(staticStringLiteral(expression.indexExpression))
        else -> null
    }

    private fun resolveCallClientView(call: JSCallExpression, scope: ClientScope): HonoClientView? {
        val required = HonoSymbols.unquote(CommonJSUtil.getModulePathIfRequireCall(call))
        if (required != null) {
            val reqRef = call.methodExpression as? JSReferenceExpression
            if (!HonoModuleSymbolResolver.isGlobalSymbol(reqRef, "require", project = project)) return null
            val file = routerResolver.resolveModuleFile(call.containingFile, required, includeDeclarations = false)
                ?: return null
            return followDefaultExport(file)
        }
        val typeArgs = extractCallTypeArguments(call)
        val callee = unwrapCallee(call.methodExpression) as? JSReferenceExpression ?: return null
        if (isHcSymbol(callee, allowTypeOnly = false)) {
            return appTypeResolver.clientTargetFromAppType(typeArgs.firstOrNull(), scope)?.let(::HonoClientView)
        }
        if (isTestClientSymbol(callee, allowTypeOnly = false)) {
            val routerArg = resolveRouterArgument(call.arguments.firstOrNull(), scope)
            val argRouter = routerResolver.router(routerArg)
            if (argRouter != null) return HonoClientView(HonoClientTarget.Router(argRouter))
            return appTypeResolver.clientTargetFromAppType(typeArgs.firstOrNull(), scope)?.let(::HonoClientView)
        }
        return resolveCalleeReturnView(callee, typeArgs, call.arguments, scope)
    }

    private fun resolveRouterArgument(arg: JSExpression?, scope: ClientScope): JSExpression? {
        var current = arg
        var currentScope = scope
        var hops = 0
        while (current != null && hops < MAX_DEPTH) {
            current = unwrapExpression(current)
            when (current) {
                is TypeScriptCastExpression -> current = current.expression
                is TypeScriptSatisfiesExpression -> current = current.expression
                is JSReferenceExpression if current.qualifier == null -> {
                    val binding = HonoConstructorResolver.resolveLocalBinding(current, typeContext = false) ?: break
                    val bound = currentScope.params[binding] ?: break
                    current = bound.expression.value
                    currentScope = bound.expression.scope
                }
                else -> break
            }
            hops++
        }
        return current
    }

    private fun resolveCalleeReturnView(
        callee: JSReferenceExpression,
        typeArgs: List<JSTypeDeclaration>,
        callArgs: Array<JSExpression>,
        callerScope: ClientScope,
    ): HonoClientView? {
        val targets = resolveCallableBindings(callee)
        if (targets.isEmpty()) return null
        val snap = snapshotVisiting()
        val capturedTypeArgs = typeArgs.map { Scoped(it, callerScope, snap) }
        val evaluatedArgs = callArgs.map { arg -> ResolvedParam(Scoped(arg, callerScope, snap)) }
        val views = targets.mapNotNull { target ->
            val enclosing = scopeFor(target, callee.containingFile, callerScope)
            resolveFunctionReturnView(target, capturedTypeArgs, evaluatedArgs, enclosing)
        }.distinct()
        return views.singleOrNull()
    }

    private fun resolveCallableBindings(reference: JSReferenceExpression): List<PsiElement> {
        val qualifier = reference.qualifier
        if (qualifier == null) {
            val local = HonoConstructorResolver.resolveLocalBinding(reference, typeContext = false) ?: reference.resolve()
            return unwrapSymbols(local, SymbolKind.CALLABLE)
        }
        val nsFile = resolveNamespaceImport(qualifier)
        if (nsFile != null) {
            val name = reference.referenceName ?: return emptyList()
            return findExports(nsFile, name, SymbolKind.CALLABLE)
                .flatMap { unwrapSymbols(it, SymbolKind.CALLABLE) }.distinct()
        }
        return reference.multiResolve(false).mapNotNull { it.element }
            .flatMap { unwrapSymbols(it, SymbolKind.CALLABLE) }.distinct()
    }

    private fun resolveFunctionReturnView(
        target: PsiElement,
        capturedTypeArgs: List<Scoped<JSTypeDeclaration>>,
        evaluatedArgs: List<ResolvedParam>,
        enclosingScope: ClientScope = ClientScope.EMPTY,
    ): HonoClientView? = withVisiting(target) {
        when (target) {
            is JSFunction -> {
                val calleeScope = buildCalleeScope(target, capturedTypeArgs, evaluatedArgs, enclosingScope)
                target.returnTypeElement?.let { retType ->
                    clientViewFromType(retType, calleeScope)?.let { return@withVisiting it }
                }
                resolveFunctionBodyReturnView(target, calleeScope)
            }
            is JSFieldVariable -> resolveCallableInitializerView(target.typeElement, target.initializer, capturedTypeArgs, evaluatedArgs, enclosingScope)
            is JSProperty -> {
                val fn = target.tryGetFunctionInitializer()
                if (fn != null) resolveFunctionReturnView(fn, capturedTypeArgs, evaluatedArgs, enclosingScope)
                else resolveCallableInitializerView(null, target.value, capturedTypeArgs, evaluatedArgs, enclosingScope)
            }
            is TypeScriptPropertySignature -> {
                val typeEl = unwrapTypeElement(target.typeElement) as? TypeScriptFunctionType ?: return@withVisiting null
                val calleeScope = buildCalleeScope(typeEl, capturedTypeArgs, evaluatedArgs, enclosingScope)
                clientViewFromType(typeEl.returnTypeElement, calleeScope)
            }
            is ES6ExportDefaultAssignment -> {
                val inner = target.expression ?: target.namedElement as? JSExpression
                resolveCallableInitializerView(null, inner, capturedTypeArgs, evaluatedArgs, enclosingScope)
                    ?: target.namedElement?.let { resolveFunctionReturnView(it, capturedTypeArgs, evaluatedArgs, enclosingScope) }
            }
            else -> null
        }
    }

    private fun resolveCallableInitializerView(
        typeElement: PsiElement?,
        initializer: JSExpression?,
        capturedTypeArgs: List<Scoped<JSTypeDeclaration>>,
        evaluatedArgs: List<ResolvedParam>,
        enclosingScope: ClientScope,
    ): HonoClientView? {
        val typeEl = unwrapTypeElement(typeElement)
        if (typeEl is TypeScriptFunctionType) {
            val calleeScope = buildCalleeScope(typeEl, capturedTypeArgs, evaluatedArgs, enclosingScope)
            clientViewFromType(typeEl.returnTypeElement, calleeScope)?.let { return it }
        }
        return when (val init = unwrapExpression(initializer)) {
            is JSFunction -> resolveFunctionReturnView(init, capturedTypeArgs, evaluatedArgs, enclosingScope)
            is JSReferenceExpression -> resolveCallableBindings(init).mapNotNull {
                resolveFunctionReturnView(it, capturedTypeArgs, evaluatedArgs, scopeFor(it, init.containingFile, enclosingScope))
            }.distinct().singleOrNull()
            else -> null
        }
    }

    private fun buildCalleeScope(
        function: JSFunction,
        capturedTypeArgs: List<Scoped<JSTypeDeclaration>>,
        evaluatedArgs: List<ResolvedParam>,
        enclosingScope: ClientScope,
    ): ClientScope {
        val nextTypes = IdentityHashMap(enclosingScope.typeArgs)
        val typeParams = (function as? TypeScriptTypeParameterListOwner)?.typeParameters.orEmpty()
        for ((index, param) in typeParams.withIndex()) {
            val supplied = capturedTypeArgs.getOrNull(index)
            if (supplied != null) {
                nextTypes[param] = supplied
            } else {
                nextTypes.remove(param)
                param.default?.let { defaultType ->
                    val defaultScope = ClientScope(IdentityHashMap(nextTypes), enclosingScope.params)
                    nextTypes[param] = Scoped(defaultType, defaultScope, snapshotVisiting())
                }
            }
        }
        val nextParams = IdentityHashMap(enclosingScope.params)
        val jsParams = function.parameters
        for ((index, param) in jsParams.withIndex()) {
            nextParams.remove(param)
            if (param.isRest) break
            val supplied = evaluatedArgs.getOrNull(index) ?: continue
            if (supplied.expression.value is JSSpreadExpression) break
            nextParams[param] = supplied
        }
        return ClientScope(nextTypes, nextParams)
    }

    private fun resolveFunctionBodyReturnView(function: JSFunction, calleeScope: ClientScope): HonoClientView? {
        val returned = mutableListOf<JSExpression>()
        val hasBlock = PsiTreeUtil.getChildOfType(function, JSBlockStatement::class.java) != null
        if (!hasBlock) {
            PsiTreeUtil.getChildrenOfTypeAsList(function, JSExpression::class.java).lastOrNull()?.let(returned::add)
        }
        if (returned.isEmpty()) {
            function.acceptChildren(object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    if (element is JSFunction) return
                    if (element is JSReturnStatement) {
                        element.expression?.let(returned::add)
                        return
                    }
                    super.visitElement(element)
                }
            })
        }
        return returned.mapNotNull { clientView(it, calleeScope) }.distinct().singleOrNull()
    }

    private fun resolveReferenceClientView(reference: JSReferenceExpression, scope: ClientScope): HonoClientView? {
        val qualifier = reference.qualifier
        if (qualifier != null) {
            val nsFile = resolveNamespaceImport(qualifier)
            if (nsFile != null) {
                val name = reference.referenceName ?: return null
                return followExportedValue(nsFile, name)
            }
            val base = clientView(qualifier, scope)
            if (base != null) return base.appendSegment(reference.referenceName)
            val resolved = reference.resolve()
            return when (resolved) {
                is JSProperty, is JSField, is TypeScriptPropertySignature -> {
                    val nextScope = scopeFor(resolved, reference.containingFile, scope)
                    followValueBinding(resolved, nextScope)
                }
                else -> null
            }
        }
        val local = HonoConstructorResolver.resolveLocalBinding(reference, typeContext = false) ?: reference.resolve()
        val nextScope = scopeFor(local, reference.containingFile, scope)
        return followValueBinding(local, nextScope)
    }

    private fun followValueBinding(binding: PsiElement?, scope: ClientScope): HonoClientView? {
        if (binding == null) return null
        val cacheable = scope.isEmpty && binding is JSVariable && isCacheableExport(binding)
        return withExportedCache(binding, cacheable) {
            withVisiting(binding) {
                // Destructured parameters (`function f({ users: u })`) implement JSParameter (a subtype of JSVariable),
                // so unwrap enclosing JSDestructuringProperty before checking plain JSParameter bindings.
                if (binding is JSVariable) {
                    resolveDestructuredBinding(binding, scope)?.let { return@withVisiting it.orElse(null) }
                }
                when (binding) {
                    is JSParameter -> resolveParameterOrDefault(binding, binding.typeElement, binding.initializer, scope)
                    is JSFieldVariable -> clientViewFromType(binding.typeElement, scope) ?: clientView(binding.initializer, scope)
                    is JSProperty -> clientView(binding.value, scope)
                    is TypeScriptPropertySignature -> clientViewFromType(binding.typeElement, scope)
                    is ES6ImportSpecifier, is ES6ImportSpecifierAlias, is ES6ImportedBinding, is ES6ExportSpecifier ->
                        unwrapSymbols(binding, SymbolKind.VARIABLE)
                            .mapNotNull { followValueBinding(it, ClientScope.EMPTY) }.distinct().singleOrNull()
                    is ES6ExportDefaultAssignment ->
                        clientView(binding.expression, scope) ?: followValueBinding(binding.namedElement, scope)
                    is JSDefinitionExpression ->
                        clientView((binding.parent as? JSAssignmentExpression)?.rOperand, scope)
                    else -> null
                }
            }
        }
    }

    /** Returns `null` when [variable] is not destructured from a resolved client; returns an empty `Optional` for terminal members like `$get`. */
    private fun resolveDestructuredBinding(variable: JSVariable, scope: ClientScope): Optional<HonoClientView>? {
        val property = variable.parent as? JSDestructuringProperty ?: return null
        if (property.destructuringElement != variable || property.isRest) return null
        val key = destructuringPropertyKey(property) ?: return null
        val obj = property.parent as? JSDestructuringObject ?: return null
        val parentView = destructuringObjectView(obj, scope) ?: return null
        return Optional.ofNullable(parentView.appendSegment(key))
    }

    private fun resolveParameterOrDefault(
        param: PsiElement,
        typeElement: PsiElement?,
        initializer: JSExpression?,
        scope: ClientScope,
    ): HonoClientView? {
        val bound = scope.params[param]
        if (bound != null) return bound.resolve(this) ?: clientViewFromType(typeElement, scope)
        return clientViewFromType(typeElement, scope) ?: clientView(initializer, scope)
    }

    private fun destructuringObjectView(obj: JSDestructuringObject?, scope: ClientScope): HonoClientView? {
        if (obj == null) return null
        return withVisiting(obj) {
            when (val parent = obj.parent) {
                is JSDestructuringElement -> resolveParameterOrDefault(parent, parent.typeElement, parent.initializer, scope)
                is JSDestructuringProperty -> {
                    if (parent.isRest) return@withVisiting null
                    val key = destructuringPropertyKey(parent) ?: return@withVisiting null
                    destructuringObjectView(parent.parent as? JSDestructuringObject, scope)?.appendSegment(key)
                }
                else -> null
            }
        }
    }

    private fun HonoClientView.appendSegment(key: String?): HonoClientView? =
        if (key != null && !HonoSymbols.isRpcTerminalMember(key)) copy(segments = segments + key) else null

    private fun findExports(file: PsiFile, name: String?, kind: SymbolKind): List<PsiElement> =
        HonoModuleSymbolResolver.findExportedInFile(
            file, name, kind, routerResolver = routerResolver, preferDeclarations = true,
        )

    private fun unwrapSymbols(element: PsiElement?, kind: SymbolKind): List<PsiElement> =
        HonoModuleSymbolResolver.unwrapImports(
            element, kind, routerResolver = routerResolver, preferDeclarations = true,
        )

    private fun resolveNamespaceImport(qualifier: JSExpression?, typeContext: Boolean = false): PsiFile? =
        HonoModuleSymbolResolver.resolveNamespaceImportFile(
            qualifier, routerResolver, includeDeclarations = true, preferDeclarations = true, typeContext = typeContext,
        )

    private fun followExportedValue(file: PsiFile, name: String?): HonoClientView? =
        findExports(file, name, SymbolKind.VARIABLE)
            .mapNotNull { followValueBinding(it, ClientScope.EMPTY) }.distinct().singleOrNull()

    private fun followDefaultExport(file: PsiFile): HonoClientView? =
        followExportedValue(file, null)
            ?: HonoModuleSymbolResolver.findCommonJsDefaults(file)
                .firstNotNullOfOrNull { clientView(it, ClientScope.EMPTY) }

    internal fun clientViewFromType(type: PsiElement?, scope: ClientScope = ClientScope.EMPTY): HonoClientView? {
        if (type == null) return null
        return memoized(typeCache, type, scope) {
            computeClientViewFromType(type, scope)
        }
    }

    private fun computeClientViewFromType(type: PsiElement, scope: ClientScope): HonoClientView? = when (type) {
        is TypeScriptParenthesizedType -> clientViewFromType(type.innerType, scope)
        is TypeScriptUnionOrIntersectionType -> {
            if (!type.isIntersectionType) null
            else type.types.mapNotNull { clientViewFromType(it, scope) }.distinct().singleOrNull()
        }
        is TypeScriptIndexedAccessType ->
            clientViewFromType(type.ownerTypeElement, scope)?.appendSegment(staticTypeStringLiteral(type.parameterTypeElement))
        is TypeScriptTypeofType -> clientView(type.expression, scope)
        is TypeScriptMappedType -> typeShapeResolver.resolveMappedType(type, scope)
        is TypeScriptConditionalType -> typeShapeResolver.resolveConditionalType(type, scope)
        is TypeScriptSingleType -> resolveSingleTypeClientView(type, scope)
        else -> null
    }

    private fun resolveSingleTypeClientView(type: TypeScriptSingleType, scope: ClientScope): HonoClientView? {
        val ref = type.typeReference() ?: return null
        val typeArgs = type.typeArguments
        if (typeArgs.size == 1 && HonoModuleSymbolResolver.isGlobalSymbol(ref, "ReturnType", typeContext = true, project = project)) {
            return resolveReturnTypeClientView(typeArgs[0], scope)
        }
        if (isClientTypeWrapper(ref, typeArgs.size)) {
            return clientViewFromType(typeArgs[0], scope)
        }
        if (HonoConstructorResolver.isImportedSymbol(ref, "Client", true, HonoSymbols::isHonoClientModule, typeContext = true)) {
            return appTypeResolver.clientTargetFromAppType(typeArgs.firstOrNull(), scope)?.let(::HonoClientView)
        }
        val resolved = resolveTypeDeclaration(ref) ?: return null
        if (resolved is TypeScriptTypeParameter) {
            val bound = scope.typeArgs[resolved] ?: return null
            return inCapturedScope(bound) { clientViewFromType(bound.value, bound.scope) }
        }
        if (resolved is TypeScriptTypeAlias) {
            return resolveTypeAliasToClientView(resolved, typeArgs, scope)
        }
        return null
    }

    private fun resolveTypeAliasToClientView(
        alias: TypeScriptTypeAlias,
        typeArgs: Array<JSTypeDeclaration>,
        scope: ClientScope,
    ): HonoClientView? {
        val cacheable = typeArgs.isEmpty() && scope.isEmpty && alias.typeParameters.isEmpty() && isCacheableExport(alias)
        return withExportedCache(alias, cacheable) {
            // Bind type parameters before marking `alias` visited so nested instantiations like `Id<Id<AppType>>` resolve.
            val nextScope = bindTypeParameters(alias, typeArgs, scope)
            withVisiting(alias) {
                clientViewFromType(alias.typeDeclaration, nextScope)?.let { return@withVisiting it }
                if (!HonoDeclarationSourceResolver.isDeclarationFile(alias.containingFile)) return@withVisiting null
                HonoDeclarationSourceResolver.resolveToSourceDeclarations(alias, alias.name).mapNotNull { src ->
                    when (src) {
                        is TypeScriptTypeAlias -> clientViewFromType(src.typeDeclaration, bindTypeParameters(src, typeArgs, scope))
                        is ES6ExportSpecifier -> withVisiting(src) {
                            (resolveTypeExportSpecifier(src) as? TypeScriptTypeAlias)?.let {
                                clientViewFromType(it.typeDeclaration, bindTypeParameters(it, typeArgs, scope))
                            }
                        }
                        else -> null
                    }
                }.distinct().singleOrNull()
            }
        }
    }

    private fun resolveReturnTypeClientView(arg: JSTypeDeclaration, scope: ClientScope): HonoClientView? {
        val unwrapped = unwrapTypeElement(arg) ?: return null
        return withVisiting(unwrapped) {
            when (unwrapped) {
                is TypeScriptTypeofType -> {
                    val expr = unwrapped.expression ?: return@withVisiting null
                    val instArgs = extractTypeArguments(expr, unwrapped)
                    val callee = unwrapCallee(expr) as? JSReferenceExpression ?: return@withVisiting null
                    if (isHcSymbol(callee, allowTypeOnly = true) || isTestClientSymbol(callee, allowTypeOnly = true)) {
                        return@withVisiting appTypeResolver.clientTargetFromAppType(instArgs.firstOrNull(), scope)
                            ?.let(::HonoClientView)
                    }
                    resolveCalleeReturnView(callee, instArgs, emptyArray(), scope)
                }
                is TypeScriptFunctionType -> clientViewFromType(unwrapped.returnTypeElement, scope)
                is TypeScriptSingleType -> {
                    val ref = unwrapped.typeReference() ?: return@withVisiting null
                    when (val resolved = resolveTypeDeclaration(ref)) {
                        is TypeScriptTypeParameter -> {
                            val bound = scope.typeArgs[resolved] ?: return@withVisiting null
                            inCapturedScope(bound) { resolveReturnTypeClientView(bound.value, bound.scope) }
                        }
                        is TypeScriptTypeAlias -> {
                            val nextScope = bindTypeParameters(resolved, unwrapped.typeArguments, scope)
                            withVisiting(resolved) {
                                val decl = resolved.typeDeclaration ?: return@withVisiting null
                                resolveReturnTypeClientView(decl, nextScope)
                            }
                        }
                        else -> null
                    }
                }
                else -> null
            }
        }
    }

    internal fun resolveTypeofVariable(ref: JSReferenceExpression): JSVariable? {
        if (ref.qualifier != null) {
            val nsFile = resolveNamespaceImport(ref.qualifier, typeContext = true)
            if (nsFile != null) {
                val name = ref.referenceName ?: return null
                return findExports(nsFile, name, SymbolKind.VARIABLE)
                    .flatMap { unwrapSymbols(it, SymbolKind.VARIABLE) }
                    .filterIsInstance<JSVariable>()
                    .distinct()
                    .singleOrNull()
            }
            val resolved = ref.resolve() ?: return null
            return unwrapSymbols(resolved, SymbolKind.VARIABLE).filterIsInstance<JSVariable>().singleOrNull()
        }
        val local = HonoConstructorResolver.resolveLocalBinding(ref, typeContext = false) ?: ref.resolve()
        if (local != null) {
            return unwrapSymbols(local, SymbolKind.VARIABLE).filterIsInstance<JSVariable>().singleOrNull()
        }
        val file = ref.containingFile ?: return null
        if (!HonoDeclarationSourceResolver.isDeclarationFile(file)) return null
        val name = ref.referenceName ?: return null
        return HonoModuleSymbolResolver.findTopLevelVariables(file, name).singleOrNull()
    }

    internal fun resolveTypeDeclaration(reference: JSReferenceExpression): PsiElement? {
        if (reference.qualifier != null) {
            val nsFile = resolveNamespaceImport(reference.qualifier, typeContext = true)
            if (nsFile != null) {
                val name = reference.referenceName ?: return null
                return findExports(nsFile, name, SymbolKind.TYPE)
                    .mapNotNull(::unwrapTypeDeclaration).distinct().singleOrNull()
            }
            return reference.multiResolve(false).mapNotNull { it.element?.let(::unwrapTypeDeclaration) }
                .distinct().singleOrNull()
        }
        val local = HonoConstructorResolver.resolveLocalBinding(reference, typeContext = true)
        if (local != null) return unwrapTypeDeclaration(local)
        val resolved = reference.multiResolve(false).mapNotNull { it.element?.let(::unwrapTypeDeclaration) }.distinct()
        if (resolved.size == 1) return resolved.single()
        return resolved.filterIsInstance<TypeScriptTypeAlias>().singleOrNull()
    }

    private fun unwrapTypeDeclaration(element: PsiElement): PsiElement? = when (element) {
        is TypeScriptTypeAlias, is TypeScriptTypeParameter, is TypeScriptMappedTypeParameter -> element
        else -> withVisiting(element) {
            when (element) {
                is ES6ExportDefaultAssignment -> element.namedElement?.let(::unwrapTypeDeclaration)
                    ?: (unwrapExpression(element.expression) as? JSReferenceExpression)?.let(::resolveTypeDeclaration)
                is ES6ImportSpecifier, is ES6ImportSpecifierAlias, is ES6ImportedBinding, is ES6ExportSpecifier ->
                    unwrapTypeSymbols(element)
                else -> element
            }
        }
    }

    private fun resolveTypeExportSpecifier(specifier: ES6ExportSpecifier): PsiElement? =
        unwrapTypeSymbols(specifier)

    internal fun resolveExportSpecifierTargets(specifier: ES6ExportSpecifier, allowVariable: Boolean): List<PsiElement> {
        val kind = if (allowVariable) SymbolKind.TYPE_OR_VARIABLE else SymbolKind.TYPE
        return unwrapSymbols(specifier, kind)
            .filter { it !== specifier }
            .mapNotNull { target ->
                if (!allowVariable && target is ES6ExportDefaultAssignment) unwrapTypeDeclaration(target) else target
            }
            .distinct()
    }

    private fun unwrapTypeSymbols(element: PsiElement): PsiElement? =
        unwrapSymbols(element, SymbolKind.TYPE)
            .filter { it !== element }
            .mapNotNull(::unwrapTypeDeclaration)
            .distinct()
            .singleOrNull()

    internal fun bindTypeParameters(
        owner: TypeScriptTypeParameterListOwner,
        typeArgs: Array<JSTypeDeclaration>,
        callerScope: ClientScope,
    ): ClientScope {
        val params = owner.typeParameters
        if (params.isEmpty()) return ClientScope.EMPTY
        val snap = snapshotVisiting()
        // Include `owner` in snapshots for its own default type arguments so self-referential defaults (e.g. `type A<T = A & A> = T`)
        // stop on the first cycle while caller-supplied arguments keep `snap` without `owner` for `Id<Id<AppType>>`.
        val defaultSnap = lazy(LazyThreadSafetyMode.NONE) {
            identitySet().apply {
                addAll(snap)
                add(owner)
            }
        }
        val map = IdentityHashMap<PsiElement, Scoped<JSTypeDeclaration>>()
        for ((index, param) in params.withIndex()) {
            val supplied = typeArgs.getOrNull(index)
            if (supplied != null) {
                map[param] = Scoped(supplied, callerScope, snap)
            } else {
                param.default?.let { defaultType ->
                    map[param] = Scoped(defaultType, ClientScope(IdentityHashMap(map), emptyMap()), defaultSnap.value)
                }
            }
        }
        return ClientScope(map, emptyMap())
    }

    internal fun isClientTypeWrapper(ref: JSReferenceExpression?, argCount: Int): Boolean {
        if (ref == null || argCount != 1) return false
        val name = ref.referenceName ?: return false
        if (name in BUILTIN_TYPE_WRAPPERS && HonoModuleSymbolResolver.isGlobalSymbol(ref, name, typeContext = true, project = project)) {
            return true
        }
        if (ref.qualifier == null && name in LOCAL_UNION_WRAPPERS) return true
        return HonoConstructorResolver.isImportedSymbol(ref, "UnionToIntersection", true, HonoSymbols::isHonoModule, typeContext = true)
    }

    internal fun isAppTypeWrapper(ref: JSReferenceExpression?, argCount: Int): Boolean {
        if (ref == null || argCount == 0) return false
        if (isClientTypeWrapper(ref, argCount)) return true
        return HonoConstructorResolver.isImportedSymbol(ref, "ApplyGlobalResponse", true, HonoSymbols::isHonoClientModule, typeContext = true) ||
            HonoConstructorResolver.isImportedSymbol(ref, "PickResponseByStatusCode", true, HonoSymbols::isHonoClientModule, typeContext = true)
    }

    private fun scopeFor(target: PsiElement?, currentFile: PsiFile?, scope: ClientScope): ClientScope {
        if (scope.isEmpty || target == null || currentFile == null) return ClientScope.EMPTY
        if (target.containingFile?.originalFile != currentFile.originalFile) return ClientScope.EMPTY
        if (HonoModuleSymbolResolver.isTopLevelInFile(target)) return ClientScope.EMPTY
        return scope
    }

    private fun isHcSymbol(reference: JSReferenceExpression?, allowTypeOnly: Boolean): Boolean =
        HonoConstructorResolver.isImportedSymbol(reference, "hc", allowTypeOnly, HonoSymbols::isHonoClientModule, typeContext = false)

    private fun isTestClientSymbol(reference: JSReferenceExpression?, allowTypeOnly: Boolean): Boolean =
        HonoConstructorResolver.isImportedSymbol(reference, "testClient", allowTypeOnly, HonoSymbols::isHonoTestingModule, typeContext = false)

    private fun isGlobalProxy(expression: JSExpression?): Boolean =
        HonoModuleSymbolResolver.isGlobalSymbol(unwrapCallee(expression) as? JSReferenceExpression, "Proxy", project = project)

    private fun isCacheableExport(element: PsiElement): Boolean =
        element.containingFile?.originalFile?.virtualFile != null &&
            HonoModuleSymbolResolver.isModuleExport(element)

    private fun exportCacheKey(element: PsiElement): ExportCacheKey? {
        val url = element.containingFile?.originalFile?.virtualFile?.url ?: return null
        return ExportCacheKey(url, element.textRange.startOffset, element is TypeScriptTypeAlias)
    }

    private fun cachedExportedClientView(element: PsiElement): Optional<HonoClientView>? {
        val key = exportCacheKey(element) ?: return null
        val cached = HonoProjectModel.cachedDeclarationMap(project, EXPORTED_CLIENT_CACHE_KEY)[key] ?: return null
        val view = cached.orElse(null) ?: return cached
        val valid = when (val target = view.target) {
            is HonoClientTarget.Router -> target.router.constructor.isValid
            is HonoClientTarget.Package -> target.packageRoot.isValid
        }
        return if (valid) cached else null
    }

    private fun storeExportedClientView(element: PsiElement, view: HonoClientView?) {
        val key = exportCacheKey(element) ?: return
        HonoProjectModel.cachedDeclarationMap(project, EXPORTED_CLIENT_CACHE_KEY)[key] = Optional.ofNullable(view)
    }

    private fun followingTerminalMethod(expression: JSExpression): String? {
        val parent = expression.parent
        return when {
            parent is JSReferenceExpression && parent.qualifier == expression ->
                HonoSymbols.rpcHttpMethod(parent.referenceName)
            parent is JSIndexedPropertyAccessExpression && parent.qualifier == expression ->
                HonoSymbols.rpcHttpMethod(staticStringLiteral(parent.indexExpression))
            else -> null
        }
    }

    private fun followingTerminalMethodInType(type: TypeScriptIndexedAccessType): String? {
        val parent = type.parent as? TypeScriptIndexedAccessType ?: return null
        if (parent.ownerTypeElement != type) return null
        return HonoSymbols.rpcHttpMethod(staticTypeStringLiteral(parent.parameterTypeElement))
    }

    private data class ExportCacheKey(val fileUrl: String, val offset: Int, val isType: Boolean)

    companion object {
        private const val MAX_DEPTH = 32
        private val BUILTIN_TYPE_WRAPPERS = setOf("Readonly", "NonNullable", "Awaited", "Required")
        private val LOCAL_UNION_WRAPPERS = setOf("UnionToIntersection", "__UnionToIntersection")
        private val EXPORTED_CLIENT_CACHE_KEY =
            Key.create<CachedValue<ConcurrentHashMap<ExportCacheKey, Optional<HonoClientView>>>>("hono.client.exportedViews")

        private fun identitySet(): MutableSet<PsiElement> = Collections.newSetFromMap(IdentityHashMap())

        internal fun unwrapExpression(expression: JSExpression?, unwrapTypeArgs: Boolean = false): JSExpression? {
            var current = expression
            while (true) {
                current = when (current) {
                    is JSParenthesizedExpression -> current.innerExpression
                    is TypeScriptNotNullExpression -> current.expression
                    is TypeScriptExpressionWithTypeArguments if unwrapTypeArgs -> current.expression
                    else -> return current
                }
            }
        }

        private fun unwrapCallee(expression: JSExpression?): JSExpression? =
            unwrapExpression(expression, unwrapTypeArgs = true)

        internal fun unwrapTypeElement(type: PsiElement?): PsiElement? {
            var current = type
            while (current is TypeScriptParenthesizedType) current = current.innerType
            return current
        }

        private fun extractCallTypeArguments(call: JSCallExpression): List<JSTypeDeclaration> =
            extractTypeArguments(call, call.methodExpression)

        private fun extractTypeArguments(vararg owners: PsiElement?): List<JSTypeDeclaration> {
            for (owner in owners) {
                if (owner == null) continue
                if (owner is TypeScriptExpressionWithTypeArguments && owner.typeArguments.isNotEmpty()) {
                    return owner.typeArguments.toList()
                }
                (owner as? TypeScriptTypeArgumentsListOwner)?.typeArgumentList?.typeArguments
                    ?.takeIf { it.isNotEmpty() }?.let { return it.toList() }
                PsiTreeUtil.getChildOfType(owner, TypeScriptTypeArgumentList::class.java)?.typeArguments
                    ?.takeIf { it.isNotEmpty() }?.let { return it.toList() }
            }
            return emptyList()
        }
    }
}
