package io.github.darleywey.honoendpoints.analysis

import com.intellij.lang.ecmascript6.psi.ES6ExportDeclaration
import com.intellij.lang.ecmascript6.psi.ES6ExportDefaultAssignment
import com.intellij.lang.ecmascript6.psi.ES6ExportSpecifier
import com.intellij.lang.ecmascript6.psi.ES6FromClause
import com.intellij.lang.ecmascript6.psi.ES6ImportExportDeclaration
import com.intellij.lang.ecmascript6.psi.ES6ImportSpecifier
import com.intellij.lang.ecmascript6.psi.ES6ImportSpecifierAlias
import com.intellij.lang.ecmascript6.psi.ES6ImportedBinding
import com.intellij.lang.javascript.psi.JSAssignmentExpression
import com.intellij.lang.javascript.psi.JSBlockStatement
import com.intellij.lang.javascript.psi.JSDefinitionExpression
import com.intellij.lang.javascript.psi.JSExecutionScope
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSFunction
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.lang.javascript.psi.ecma6.TypeScriptInterface
import com.intellij.lang.javascript.psi.ecma6.TypeScriptModule
import com.intellij.lang.javascript.psi.ecma6.TypeScriptSingleType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeAlias
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeParameter
import com.intellij.lang.javascript.psi.ecmal4.JSAttributeList
import com.intellij.lang.javascript.psi.ecmal4.JSAttributeListOwner
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import java.util.Collections
import java.util.IdentityHashMap

/** Declaration categories matched by [HonoModuleSymbolResolver] export and import lookups. */
internal enum class SymbolKind(
    val allowType: Boolean,
    val allowVariable: Boolean,
    val allowFunction: Boolean,
) {
    TYPE(allowType = true, allowVariable = false, allowFunction = false),
    VARIABLE(allowType = false, allowVariable = true, allowFunction = false),
    CALLABLE(allowType = false, allowVariable = true, allowFunction = true),
    TYPE_OR_VARIABLE(allowType = true, allowVariable = true, allowFunction = false),
}

/** Shared helpers for top-level JS/TS exports, imports, CJS defaults, and symbol provenance. */
internal object HonoModuleSymbolResolver {
    fun isTopLevelInFile(element: PsiElement, file: PsiFile = element.containingFile): Boolean {
        var current = element.parent
        while (current != null && current !== file) {
            if (isNestedScope(current)) return false
            current = current.parent
        }
        return current === file
    }

    fun isModuleExport(element: PsiElement): Boolean {
        val file = element.containingFile ?: return false
        if (!isTopLevelInFile(element, file)) return false
        var current: PsiElement? = element
        while (current != null && current !== file) {
            if (current is ES6ExportDeclaration || current is ES6ExportDefaultAssignment) return true
            val attributes = (current as? JSAttributeListOwner)?.attributeList
            if (attributes?.hasModifier(JSAttributeList.ModifierType.EXPORT) == true) return true
            current = current.parent
        }
        return false
    }

    /** Returns the exported name referenced in the source module (`null` denotes `default`). */
    fun sourceExportName(specifier: ES6ExportSpecifier): String? =
        normalizeExportName(specifier.referenceName)

    fun normalizeExportName(name: String?): String? = name?.takeIf { it != "default" }

    /**
     * Collects top-level exported declarations matching [exportedName] (`null` or `"default"` for default exports).
     * Walks top-level statements once without descending into function, class, or `namespace`/`declare module` bodies.
     */
    fun findExportedInFile(
        file: PsiFile,
        exportedName: String?,
        kind: SymbolKind = SymbolKind.TYPE,
        routerResolver: HonoRouterResolver = HonoRouterResolver(),
        preferDeclarations: Boolean = kind == SymbolKind.TYPE,
        visitedFiles: MutableSet<PsiFile> = hashSetOf(),
    ): List<PsiElement> = findExportedInFile(
        file, exportedName, kind, routerResolver, preferDeclarations, visitedFiles,
        visitedSpecifiers = Collections.newSetFromMap(IdentityHashMap()),
    )

    private fun findExportedInFile(
        file: PsiFile,
        exportedName: String?,
        kind: SymbolKind,
        routerResolver: HonoRouterResolver,
        preferDeclarations: Boolean,
        visitedFiles: MutableSet<PsiFile>,
        visitedSpecifiers: MutableSet<PsiElement>,
    ): List<PsiElement> {
        ProgressManager.checkCanceled()
        val psiFile = routerResolver.canonicalFile(file)
        if (!visitedFiles.add(psiFile)) return emptyList()
        val targetName = normalizeExportName(exportedName)
        val expectedDeclaredName = targetName ?: "default"
        val directResults = mutableListOf<PsiElement>()
        val specifierResults = mutableListOf<ES6ExportSpecifier>()
        val starReExports = mutableListOf<ES6ExportDeclaration>()

        fun matchesNamedExport(node: PsiElement, name: String?): Boolean =
            targetName != null && name == targetName && isModuleExport(node)

        fun visitTopLevel(node: PsiElement) {
            ProgressManager.checkCanceled()
            when (node) {
                is ES6ExportDefaultAssignment -> if (targetName == null) directResults += node
                is ES6ExportDeclaration -> {
                    if (node.isExportAll) {
                        if (targetName != null) starReExports += node
                        return
                    }
                    for (specifier in node.exportSpecifiers) {
                        if (specifier.declaredName == expectedDeclaredName) specifierResults += specifier
                    }
                    var child = node.firstChild
                    while (child != null) {
                        if (child is TypeScriptTypeAlias || child is JSFunction ||
                            (child !is ES6ExportSpecifier && !isNestedScope(child))
                        ) {
                            visitTopLevel(child)
                        }
                        child = child.nextSibling
                    }
                }
                is TypeScriptTypeAlias -> if (kind.allowType && matchesNamedExport(node, node.name)) directResults += node
                is JSVariable -> if (kind.allowVariable && matchesNamedExport(node, node.name)) directResults += node
                is JSFunction -> if (kind.allowFunction && matchesNamedExport(node, node.name)) directResults += node
                else -> {
                    if (isNestedScope(node) || node is ES6ImportExportDeclaration) return
                    var child = node.firstChild
                    while (child != null) {
                        visitTopLevel(child)
                        child = child.nextSibling
                    }
                }
            }
        }

        var child = psiFile.firstChild
        while (child != null) {
            visitTopLevel(child)
            child = child.nextSibling
        }

        if (directResults.isNotEmpty() || targetName == null || starReExports.isEmpty()) {
            return (directResults + specifierResults).distinct()
        }
        // Only let explicit export specifiers shadow `export *` when at least one resolves to the requested SymbolKind.
        val resolvedSpecs = specifierResults.flatMap { spec ->
            unwrapImports(spec, kind, routerResolver, preferDeclarations, visitedSpecifiers)
        }.filter { matchesKind(it, kind) }.distinct()
        if (resolvedSpecs.isNotEmpty()) return resolvedSpecs

        val starResults = mutableListOf<PsiElement>()
        val preferDts = preferDeclarations || HonoDeclarationSourceResolver.isDeclarationFile(psiFile)
        for (exportAll in starReExports) {
            val targetFile = routerResolver.resolveFromClause(
                exportAll.fromClause,
                psiFile,
                includeDeclarations = true,
                preferDeclarations = preferDts,
            ) ?: continue
            starResults += findExportedInFile(
                targetFile, targetName, kind, routerResolver, preferDts, visitedFiles, visitedSpecifiers,
            )
        }
        return starResults.distinct()
    }

    private fun findTopLevelTypeAliases(file: PsiFile, name: String): List<TypeScriptTypeAlias> =
        findTopLevelDeclarations(file, TypeScriptTypeAlias::class.java) { it.name == name }

    fun findTopLevelVariables(file: PsiFile, name: String): List<JSVariable> =
        findTopLevelDeclarations(file, JSVariable::class.java) { it.name == name }

    private fun <T : PsiElement> findTopLevelDeclarations(
        file: PsiFile,
        type: Class<T>,
        matches: (T) -> Boolean,
    ): List<T> {
        val results = mutableListOf<T>()
        fun visit(node: PsiElement) {
            ProgressManager.checkCanceled()
            if (type.isInstance(node)) {
                val typed = type.cast(node)
                if (matches(typed)) results += typed
                return
            }
            if (isNestedScope(node)) return
            var child = node.firstChild
            while (child != null) {
                visit(child)
                child = child.nextSibling
            }
        }
        var child = file.firstChild
        while (child != null) {
            visit(child)
            child = child.nextSibling
        }
        return results
    }

    fun findCommonJsDefaults(file: PsiFile): List<JSExpression> {
        val results = mutableListOf<JSExpression>()
        PsiTreeUtil.findChildrenOfType(file, JSAssignmentExpression::class.java).forEach { assignment ->
            ProgressManager.checkCanceled()
            if (!isTopLevelInFile(assignment, file)) return@forEach
            val left = assignment.lOperand
            val target = when (left) {
                is JSReferenceExpression -> left
                is JSDefinitionExpression -> left.expression as? JSReferenceExpression
                else -> null
            } ?: return@forEach
            val text = target.text
            if (text == "module.exports" || text == "exports") {
                assignment.rOperand?.let(results::add)
            }
        }
        return results
    }

    fun resolveNamespaceImportFile(
        qualifier: JSExpression?,
        routerResolver: HonoRouterResolver,
        includeDeclarations: Boolean,
        preferDeclarations: Boolean,
        typeContext: Boolean = false,
    ): PsiFile? {
        val qualRef = qualifier as? JSReferenceExpression ?: return null
        if (qualRef.qualifier != null) return null
        val primary = HonoConstructorResolver.resolveLocalBinding(qualRef, typeContext = typeContext)
        val ns = (primary ?: HonoConstructorResolver.resolveLocalBinding(qualRef, typeContext = !typeContext)) as? ES6ImportedBinding
            ?: return null
        if (!ns.isNamespaceImport) return null
        return routerResolver.resolveFromClause(
            ns.declaration?.fromClause,
            ns.containingFile,
            includeDeclarations = includeDeclarations,
            preferDeclarations = preferDeclarations,
        )
    }

    fun isGlobalSymbol(
        reference: JSReferenceExpression?,
        expectedName: String? = null,
        typeContext: Boolean = false,
        project: Project? = reference?.project,
    ): Boolean {
        if (reference == null || reference.qualifier != null) return false
        if (expectedName != null && reference.referenceName != expectedName) return false
        if (HonoConstructorResolver.resolveLocalBinding(reference, typeContext = typeContext) != null) return false
        val resolved = reference.resolve() ?: return true
        val containingFile = resolved.containingFile ?: return false
        if (containingFile == reference.containingFile) return false
        val vf = containingFile.originalFile.virtualFile ?: return true
        val proj = project ?: return true
        val fileIndex = ProjectRootManager.getInstance(proj).fileIndex
        return !fileIndex.isInContent(vf) || "/node_modules/" in vf.path
    }

    fun isHonoClassReference(ref: JSReferenceExpression?): Boolean =
        HonoConstructorResolver.isImportedSymbol(ref, "Hono", true, HonoSymbols::isHonoModule) ||
            HonoConstructorResolver.isImportedSymbol(ref, "HonoBase", true, HonoSymbols::isHonoModule)

    /**
     * Follows ES6 import/re-export specifiers and default import bindings to their target declarations.
     * Uses an isolated identity-based `visited` set and never falls back to local declarations on re-exports.
     */
    fun unwrapImports(
        element: PsiElement?,
        kind: SymbolKind,
        routerResolver: HonoRouterResolver,
        preferDeclarations: Boolean = true,
    ): List<PsiElement> = unwrapImports(
        element, kind, routerResolver, preferDeclarations,
        visited = Collections.newSetFromMap(IdentityHashMap()),
    )

    private fun unwrapImports(
        element: PsiElement?,
        kind: SymbolKind,
        routerResolver: HonoRouterResolver,
        preferDeclarations: Boolean,
        visited: MutableSet<PsiElement>,
    ): List<PsiElement> {
        if (element == null) return emptyList()

        fun follow(node: PsiElement): List<PsiElement> {
            ProgressManager.checkCanceled()
            // Only guard forwarding import/export nodes so terminal declarations resolved while checking `export *`
            // shadowing are not dropped when the outer `followFrom` re-visits them.
            if (node !is ES6ImportSpecifier && node !is ES6ImportSpecifierAlias &&
                node !is ES6ImportedBinding && node !is ES6ExportSpecifier
            ) {
                return listOf(node)
            }
            if (!visited.add(node)) return emptyList()

            fun followFrom(fromClause: ES6FromClause?, name: String?): List<PsiElement> {
                val file = routerResolver.resolveFromClause(
                    fromClause,
                    node.containingFile,
                    includeDeclarations = true,
                    preferDeclarations = preferDeclarations,
                ) ?: return emptyList()
                return findExportedInFile(
                    file, name, kind, routerResolver, preferDeclarations, hashSetOf(), visited,
                ).flatMap(::follow).distinct()
            }

            return when (node) {
                is ES6ImportSpecifier ->
                    followFrom(node.declaration?.fromClause, normalizeExportName(node.referenceName)).ifEmpty {
                        node.resolveOverAliases(hashSetOf()).mapNotNull { it.element }
                            .filter { it !== node }
                            .flatMap(::follow).distinct()
                    }
                is ES6ImportSpecifierAlias -> HonoConstructorResolver.importSpecifier(node)?.let(::follow).orEmpty()
                is ES6ImportedBinding -> if (node.isNamespaceImport) {
                    emptyList()
                } else {
                    followFrom(node.declaration?.fromClause, null).ifEmpty {
                        node.findReferencedElements().filter { it !== node }.flatMap(::follow).distinct()
                    }
                }
                is ES6ExportSpecifier -> {
                    val decl = node.declaration
                    if (decl != null && decl.isReExport) {
                        followFrom(decl.fromClause, sourceExportName(node))
                    } else {
                        resolveLocalExportSpecifier(node, kind, ::follow)
                    }
                }
                else -> listOf(node)
            }
        }
        return follow(element)
    }

    private fun resolveLocalExportSpecifier(
        specifier: ES6ExportSpecifier,
        kind: SymbolKind,
        follow: (PsiElement) -> List<PsiElement>,
    ): List<PsiElement> {
        val refName = specifier.referenceName
        if (refName != null && kind == SymbolKind.TYPE) {
            val local = findTopLevelTypeAliases(specifier.containingFile, refName)
            if (local.size == 1) return local
        }
        return specifier.resolveOverAliases(hashSetOf()).mapNotNull { it.element }
            .filter { it !== specifier }
            .flatMap(follow).distinct()
    }

    private fun matchesKind(element: PsiElement, kind: SymbolKind): Boolean = when (element) {
        is TypeScriptTypeAlias, is TypeScriptInterface, is TypeScriptTypeParameter -> kind.allowType
        is JSVariable -> kind.allowVariable
        is JSFunction -> kind.allowFunction
        else -> true
    }

    private fun isNestedScope(element: PsiElement): Boolean =
        element is JSFunction || element is JSBlockStatement || element is JSClass ||
            element is TypeScriptModule || element is JSExecutionScope
}

internal fun TypeScriptSingleType.typeReference(): JSReferenceExpression? =
    PsiTreeUtil.getChildOfType(this, JSReferenceExpression::class.java)
