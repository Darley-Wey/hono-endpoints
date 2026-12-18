package io.github.darleywey.honoendpoints.analysis

import com.intellij.lang.ecmascript6.psi.ES6ExportDefaultAssignment
import com.intellij.lang.ecmascript6.psi.ES6ExportSpecifier
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.lang.javascript.psi.ecma6.JSTypeDeclaration
import com.intellij.lang.javascript.psi.ecma6.TypeScriptObjectType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptParenthesizedType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptPropertySignature
import com.intellij.lang.javascript.psi.ecma6.TypeScriptSingleType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeAlias
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeParameter
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeofType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptUnionOrIntersectionType
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import io.github.darleywey.honoendpoints.framework.HonoPath
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import java.util.IdentityHashMap

/** Resolves `AppType` type arguments (including compiled `.d.ts` aliases and schema fallbacks) to [HonoClientTarget]. */
internal class HonoAppTypeResolver(
    private val project: Project,
    private val owner: HonoClientResolver,
) {
    private val appTypeCache = IdentityHashMap<PsiElement, HonoClientTarget?>()

    fun clientTargetFromAppType(type: PsiElement?, scope: ClientScope = ClientScope.EMPTY): HonoClientTarget? {
        if (type == null) return null
        return owner.memoized(appTypeCache, type, scope) {
            computeAppTypeTarget(type, scope)
        }
    }

    private fun computeAppTypeTarget(type: PsiElement, scope: ClientScope): HonoClientTarget? = when (type) {
        is TypeScriptParenthesizedType -> clientTargetFromAppType(type.innerType, scope)
        is TypeScriptTypeofType -> {
            val expr = type.expression
            owner.routerResolver.router(expr)?.let { return HonoClientTarget.Router(it) }
            val ref = HonoClientResolver.unwrapExpression(expr) as? JSReferenceExpression
            val decl = ref?.let(owner::resolveTypeofVariable)
            if (decl != null && HonoDeclarationSourceResolver.isDeclarationFile(decl.containingFile)) {
                resolveDtsVariableToTarget(decl)
            } else {
                null
            }
        }
        is TypeScriptSingleType -> {
            val ref = type.typeReference() ?: return null
            val typeArgs = type.typeArguments
            if (owner.isAppTypeWrapper(ref, typeArgs.size)) {
                return clientTargetFromAppType(typeArgs[0], scope)
            }
            val resolved = owner.resolveTypeDeclaration(ref) ?: return null
            when (resolved) {
                is TypeScriptTypeParameter -> {
                    val bound = scope.typeArgs[resolved] ?: return null
                    owner.inCapturedScope(bound) { clientTargetFromAppType(bound.value, bound.scope) }
                }
                is TypeScriptTypeAlias -> resolveTypeAliasToAppTarget(resolved, typeArgs, scope)
                else -> null
            }
        }
        else -> null
    }

    private fun resolveTypeAliasToAppTarget(
        alias: TypeScriptTypeAlias,
        typeArgs: Array<JSTypeDeclaration>,
        scope: ClientScope,
    ): HonoClientTarget? {
        val nextScope = owner.bindTypeParameters(alias, typeArgs, scope)
        return owner.withVisiting(alias) {
            if (HonoDeclarationSourceResolver.isDeclarationFile(alias.containingFile)) {
                resolveDtsAliasToAppTarget(alias, typeArgs, scope, nextScope)
            } else {
                clientTargetFromAppType(alias.typeDeclaration, nextScope)
            }
        }
    }

    private fun resolveDtsAliasToAppTarget(
        alias: TypeScriptTypeAlias,
        typeArgs: Array<JSTypeDeclaration>,
        scope: ClientScope,
        nextScope: ClientScope,
    ): HonoClientTarget? {
        val decl = HonoClientResolver.unwrapTypeElement(alias.typeDeclaration)
        val sources = HonoDeclarationSourceResolver.resolveToSourceDeclarations(alias, alias.name, allowVariable = false)
        resolveSourceCandidatesToTarget(sources, typeArgs, scope)?.let { return it }

        // Follow wrappers or cross-file / same-file `.d.ts` aliases (e.g. `type Base = typeof app; export type AppType = Base`).
        if (decl is TypeScriptSingleType && !HonoModuleSymbolResolver.isHonoClassReference(decl.typeReference())) {
            val targetRef = decl.typeReference()
            if (owner.isAppTypeWrapper(targetRef, decl.typeArguments.size)) {
                clientTargetFromAppType(decl.typeArguments[0], nextScope)?.let { return it }
                if (!isInlineHonoType(decl.typeArguments[0])) return null
            } else {
                when (val targetDecl = targetRef?.let(owner::resolveTypeDeclaration)) {
                    is TypeScriptTypeParameter -> {
                        val bound = nextScope.typeArgs[targetDecl]
                        if (bound != null) {
                            return owner.inCapturedScope(bound) { clientTargetFromAppType(bound.value, bound.scope) }
                        }
                    }
                    is TypeScriptTypeAlias -> {
                        val resolved = resolveTypeAliasToAppTarget(targetDecl, decl.typeArguments, nextScope)
                        if (resolved != null || decl.typeArguments.isEmpty()) return resolved
                    }
                }
            }
        } else if (decl is TypeScriptTypeofType) {
            val varRef = HonoClientResolver.unwrapExpression(decl.expression) as? JSReferenceExpression
            val dtsVar = varRef?.let(owner::resolveTypeofVariable) ?: return null
            if (HonoDeclarationSourceResolver.isDeclarationFile(dtsVar.containingFile)) {
                return resolveDtsVariableToTarget(dtsVar)
            }
            return owner.routerResolver.router(decl.expression)?.let(HonoClientTarget::Router)
        }
        val packageRoot = HonoDeclarationSourceResolver.findWorkspacePackageRoot(project, alias.containingFile)
            ?: return null
        val schemaPaths = collectSchemaPaths(decl)
        if (!looksLikeHonoAppType(decl, schemaPaths)) return null
        return HonoClientTarget.Package(packageRoot, schemaPaths)
    }

    private fun resolveDtsVariableToTarget(variable: JSVariable): HonoClientTarget? = owner.withVisiting(variable) {
        val sources = HonoDeclarationSourceResolver.resolveToSourceDeclarations(variable, variable.name, allowVariable = true)
        resolveSourceCandidatesToTarget(sources, emptyArray(), ClientScope.EMPTY, allowVariable = true)?.let { return@withVisiting it }
        if (isExportedAsDefault(variable, variable.containingFile)) {
            val defaults = HonoDeclarationSourceResolver.resolveToSourceDeclarations(variable, null, allowVariable = true)
            resolveSourceCandidatesToTarget(defaults, emptyArray(), ClientScope.EMPTY, allowVariable = true)?.let { return@withVisiting it }
        }
        val packageRoot = HonoDeclarationSourceResolver.findWorkspacePackageRoot(project, variable.containingFile)
            ?: return@withVisiting null
        val typeEl = HonoClientResolver.unwrapTypeElement(variable.typeElement)
        val schemaPaths = collectSchemaPaths(typeEl)
        // Allow `declare const app: any` / untyped `typeof app` only when explicitly inside `hc<typeof app>`,
        // while rejecting concrete unrelated declarations such as `declare const version: string`.
        if (typeEl != null && !isAnyOrUnknownType(typeEl) && !looksLikeHonoAppType(typeEl, schemaPaths)) {
            return@withVisiting null
        }
        HonoClientTarget.Package(packageRoot, schemaPaths)
    }

    private fun resolveSourceCandidatesToTarget(
        candidates: List<PsiElement>,
        typeArgs: Array<JSTypeDeclaration>,
        scope: ClientScope,
        allowVariable: Boolean = false,
    ): HonoClientTarget? {
        val targets = candidates.mapNotNull { candidate ->
            when (candidate) {
                is TypeScriptTypeAlias -> if (!HonoDeclarationSourceResolver.isDeclarationFile(candidate.containingFile)) {
                    resolveTypeAliasToAppTarget(candidate, typeArgs, scope)
                } else {
                    null
                }
                is JSVariable -> owner.routerResolver.router(candidate.initializer)?.let(HonoClientTarget::Router)
                is ES6ExportDefaultAssignment -> {
                    val router = owner.routerResolver.router(candidate.expression)
                        ?: (candidate.namedElement as? JSVariable)?.initializer?.let(owner.routerResolver::router)
                    router?.let(HonoClientTarget::Router)
                }
                is ES6ExportSpecifier -> owner.withVisiting(candidate) {
                    val unwrapped = owner.resolveExportSpecifierTargets(candidate, allowVariable)
                    resolveSourceCandidatesToTarget(unwrapped, typeArgs, scope, allowVariable)
                }
                else -> null
            }
        }.distinct()
        return targets.singleOrNull()
    }

    private fun isExportedAsDefault(variable: JSVariable, file: PsiFile?): Boolean {
        val name = variable.name ?: return false
        if (file == null || variable.containingFile?.originalFile != file.originalFile) return false
        return HonoModuleSymbolResolver.findExportedInFile(
            file,
            exportedName = null,
            kind = SymbolKind.VARIABLE,
            routerResolver = owner.routerResolver,
        ).any { export ->
            when (export) {
                is ES6ExportDefaultAssignment -> {
                    val ref = HonoClientResolver.unwrapExpression(export.expression) as? JSReferenceExpression
                    ref != null && ref.qualifier == null && ref.referenceName == name
                }
                is ES6ExportSpecifier -> export.declaration?.isReExport != true &&
                    export.declaredName == "default" && export.referenceName == name
                else -> false
            }
        }
    }

    private fun isAnyOrUnknownType(type: PsiElement): Boolean {
        val text = type.text?.trim()
        return text == "any" || text == "unknown"
    }

    private fun isInlineHonoType(type: PsiElement?, depth: Int = 0): Boolean {
        if (depth > MAX_SCHEMA_DEPTH) return false
        val unwrapped = HonoClientResolver.unwrapTypeElement(type) ?: return false
        return when (unwrapped) {
            is TypeScriptSingleType -> {
                val ref = unwrapped.typeReference()
                HonoModuleSymbolResolver.isHonoClassReference(ref) ||
                    (owner.isAppTypeWrapper(ref, unwrapped.typeArguments.size) &&
                        isInlineHonoType(unwrapped.typeArguments[0], depth + 1))
            }
            is TypeScriptUnionOrIntersectionType ->
                unwrapped.types.any { isInlineHonoType(it, depth + 1) }
            else -> false
        }
    }

    private fun looksLikeHonoAppType(
        decl: PsiElement?,
        schemaPaths: Set<String>,
        depth: Int = 0,
        visited: IdentityHashMap<PsiElement, Boolean> = IdentityHashMap(),
    ): Boolean {
        if (schemaPaths.isNotEmpty()) return true
        if (decl == null || depth > MAX_SCHEMA_DEPTH) return false
        if (visited.put(decl, true) != null) return false
        ProgressManager.checkCanceled()
        return when (decl) {
            is TypeScriptTypeofType -> {
                val ref = HonoClientResolver.unwrapExpression(decl.expression) as? JSReferenceExpression ?: return false
                val variable = owner.resolveTypeofVariable(ref) ?: return false
                val typeEl = HonoClientResolver.unwrapTypeElement(variable.typeElement)
                typeEl == null || isAnyOrUnknownType(typeEl) || looksLikeHonoAppType(typeEl, emptySet(), depth + 1, visited)
            }
            is TypeScriptSingleType -> {
                val ref = decl.typeReference()
                if (HonoModuleSymbolResolver.isHonoClassReference(ref)) return true
                if (owner.isAppTypeWrapper(ref, decl.typeArguments.size)) {
                    return looksLikeHonoAppType(HonoClientResolver.unwrapTypeElement(decl.typeArguments[0]), emptySet(), depth + 1, visited)
                }
                val alias = ref?.let(owner::resolveTypeDeclaration) as? TypeScriptTypeAlias ?: return false
                looksLikeHonoAppType(HonoClientResolver.unwrapTypeElement(alias.typeDeclaration), emptySet(), depth + 1, visited)
            }
            is TypeScriptUnionOrIntersectionType ->
                decl.types.any { looksLikeHonoAppType(HonoClientResolver.unwrapTypeElement(it), emptySet(), depth + 1, visited) }
            else -> false
        }
    }

    private fun collectSchemaPaths(typeElement: PsiElement?): Set<String> {
        val unwrapped = HonoClientResolver.unwrapTypeElement(typeElement) ?: return emptySet()
        if (unwrapped is TypeScriptTypeofType) {
            val ref = HonoClientResolver.unwrapExpression(unwrapped.expression) as? JSReferenceExpression ?: return emptySet()
            val variable = owner.resolveTypeofVariable(ref) ?: return emptySet()
            return extractHonoSchemaPaths(variable.typeElement)
        }
        return extractHonoSchemaPaths(unwrapped)
    }

    /** Extracts literal route path keys (starting with `/`) from a `Hono` / `HonoBase` schema type argument. */
    private fun extractHonoSchemaPaths(typeElement: PsiElement?): Set<String> {
        val out = linkedSetOf<String>()
        val visited = IdentityHashMap<PsiElement, Boolean>()
        val routeVisited = IdentityHashMap<PsiElement, MutableSet<String>>()
        val nodesRemaining = intArrayOf(MAX_SCHEMA_NODES)
        collectHonoSchema(typeElement, 0, visited, routeVisited, nodesRemaining, out)
        return out
    }

    private fun collectHonoSchema(
        typeElement: PsiElement?,
        depth: Int,
        visited: IdentityHashMap<PsiElement, Boolean>,
        routeVisited: IdentityHashMap<PsiElement, MutableSet<String>>,
        nodesRemaining: IntArray,
        out: MutableSet<String>,
    ) {
        if (typeElement == null || depth > MAX_SCHEMA_DEPTH || out.size >= MAX_SCHEMA_PATHS || nodesRemaining[0] <= 0) return
        if (visited.put(typeElement, true) != null) return
        nodesRemaining[0]--
        ProgressManager.checkCanceled()
        when (typeElement) {
            is TypeScriptParenthesizedType ->
                collectHonoSchema(typeElement.innerType, depth + 1, visited, routeVisited, nodesRemaining, out)
            is TypeScriptUnionOrIntersectionType -> {
                for (member in typeElement.types) {
                    collectHonoSchema(member, depth + 1, visited, routeVisited, nodesRemaining, out)
                }
            }
            is TypeScriptTypeofType -> {
                val ref = HonoClientResolver.unwrapExpression(typeElement.expression) as? JSReferenceExpression ?: return
                val variable = owner.resolveTypeofVariable(ref) ?: return
                collectHonoSchema(variable.typeElement, depth + 1, visited, routeVisited, nodesRemaining, out)
            }
            is TypeScriptSingleType -> {
                val ref = typeElement.typeReference()
                if (HonoModuleSymbolResolver.isHonoClassReference(ref)) {
                    typeElement.typeArguments.getOrNull(1)?.let { schema ->
                        collectSchemaRouteKeys(schema, "/", depth + 1, routeVisited, nodesRemaining, out)
                    }
                } else if (owner.isAppTypeWrapper(ref, typeElement.typeArguments.size)) {
                    collectHonoSchema(typeElement.typeArguments[0], depth + 1, visited, routeVisited, nodesRemaining, out)
                } else {
                    val alias = ref?.let(owner::resolveTypeDeclaration) as? TypeScriptTypeAlias ?: return
                    collectHonoSchema(alias.typeDeclaration, depth + 1, visited, routeVisited, nodesRemaining, out)
                }
            }
        }
    }

    private fun collectSchemaRouteKeys(
        typeElement: PsiElement?,
        prefix: String,
        depth: Int,
        visited: IdentityHashMap<PsiElement, MutableSet<String>>,
        nodesRemaining: IntArray,
        out: MutableSet<String>,
    ) {
        if (typeElement == null || depth > MAX_SCHEMA_DEPTH || out.size >= MAX_SCHEMA_PATHS || nodesRemaining[0] <= 0) return
        if (!visited.getOrPut(typeElement, ::hashSetOf).add(prefix)) return
        nodesRemaining[0]--
        ProgressManager.checkCanceled()
        when (typeElement) {
            is TypeScriptParenthesizedType ->
                collectSchemaRouteKeys(typeElement.innerType, prefix, depth + 1, visited, nodesRemaining, out)
            // Hono combines chained methods with `&` and `.route()` sub-schemas with `|`.
            is TypeScriptUnionOrIntersectionType -> {
                for (member in typeElement.types) {
                    collectSchemaRouteKeys(member, prefix, depth + 1, visited, nodesRemaining, out)
                }
            }
            is TypeScriptObjectType -> {
                for (member in typeElement.typeMembers) {
                    if (out.size >= MAX_SCHEMA_PATHS) break
                    val prop = member as? TypeScriptPropertySignature ?: continue
                    val key = HonoSymbols.unquote(prop.memberName) ?: continue
                    if (key.startsWith("/")) out += HonoPath.merge(prefix, key)
                }
            }
            is TypeScriptSingleType -> {
                val ref = typeElement.typeReference() ?: return
                if (HonoConstructorResolver.isImportedSymbol(ref, "ToSchema", true, HonoSymbols::isHonoModule, typeContext = true)) {
                    val path = staticTypeStringLiteral(typeElement.typeArguments.getOrNull(1))
                    if (path != null && path.startsWith("/")) out += HonoPath.merge(prefix, path)
                    return
                }
                if (HonoConstructorResolver.isImportedSymbol(ref, "MergeSchemaPath", true, HonoSymbols::isHonoModule, typeContext = true)) {
                    val subPath = staticTypeStringLiteral(typeElement.typeArguments.getOrNull(1)) ?: return
                    val nextPrefix = HonoPath.merge(prefix, subPath)
                    collectSchemaRouteKeys(typeElement.typeArguments.getOrNull(0), nextPrefix, depth + 1, visited, nodesRemaining, out)
                    return
                }
                val alias = owner.resolveTypeDeclaration(ref) as? TypeScriptTypeAlias
                if (alias != null) {
                    collectSchemaRouteKeys(alias.typeDeclaration, prefix, depth + 1, visited, nodesRemaining, out)
                }
            }
        }
    }

    companion object {
        private const val MAX_SCHEMA_DEPTH = 32
        private const val MAX_SCHEMA_PATHS = 512
        private const val MAX_SCHEMA_NODES = 4096
    }
}
