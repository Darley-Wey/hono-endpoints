package io.github.darleywey.honoendpoints.analysis

import com.intellij.lang.ecmascript6.psi.ES6ExportDefaultAssignment
import com.intellij.lang.ecmascript6.psi.ES6ExportSpecifier
import com.intellij.lang.ecmascript6.psi.ES6FromClause
import com.intellij.lang.ecmascript6.psi.ES6ImportSpecifier
import com.intellij.lang.ecmascript6.psi.ES6ImportedBinding
import com.intellij.lang.javascript.frameworks.commonjs.CommonJSUtil
import com.intellij.lang.javascript.psi.JSAssignmentExpression
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSDefinitionExpression
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.lang.javascript.psi.JSNewExpression
import com.intellij.lang.javascript.psi.JSParenthesizedExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import io.github.darleywey.honoendpoints.framework.HonoPath
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import io.github.darleywey.honoendpoints.model.HonoMount
import io.github.darleywey.honoendpoints.model.HonoNavigationSite
import io.github.darleywey.honoendpoints.model.HonoRouteDefinition
import io.github.darleywey.honoendpoints.model.HonoRouter
import io.github.darleywey.honoendpoints.model.HonoRouterView
import java.util.IdentityHashMap
import java.util.Locale

/** Follows expressions to a Hono router view without guessing unresolved prefixes. */
internal class HonoRouterResolver {
    private val views = IdentityHashMap<JSExpression, HonoRouterView?>()
    private val visiting = IdentityHashMap<PsiElement, Boolean>()

    fun view(expression: JSExpression?): HonoRouterView? {
        ProgressManager.checkCanceled()
        if (expression == null) return null
        if (views.containsKey(expression)) return views[expression]
        if (visiting.put(expression, true) != null) return null
        val resolved = try {
            resolveView(expression)
        } finally {
            visiting.remove(expression)
        }
        views[expression] = resolved
        return resolved
    }

    fun router(expression: JSExpression?): HonoRouter? = view(expression)?.router

    fun navigationSite(call: JSCallExpression): HonoNavigationSite? {
        if (call is JSNewExpression) return view(call)?.let { HonoNavigationSite(call, it, null) }
        val reference = call.methodExpression as? JSReferenceExpression ?: return null
        return when (reference.referenceName) {
            "route" -> mount(call)?.let { HonoNavigationSite(call, it.parent, it.target, isMount = true) }
            "basePath" -> {
                val path = view(call)?.basePathTarget ?: return null
                view(reference.qualifier)?.let { HonoNavigationSite(call, it, path) }
            }
            else -> routeDefinition(call)?.let { HonoNavigationSite(call, it.view, it.target, it.method) }
        }
    }

    fun mount(call: JSCallExpression): HonoMount? {
        val reference = call.methodExpression as? JSReferenceExpression ?: return null
        if (reference.referenceName != "route") return null
        val target = call.arguments.firstOrNull() as? JSLiteralExpression ?: return null
        val prefix = target.stringValue ?: return null
        val parent = view(reference.qualifier) ?: return null
        val child = router(call.arguments.getOrNull(1)) ?: return null
        return HonoMount(parent, child, prefix, call, target)
    }

    fun routeDefinition(call: JSCallExpression): HonoRouteDefinition? {
        val reference = call.methodExpression as? JSReferenceExpression ?: return null
        val method = reference.referenceName?.takeIf(HonoSymbols::isHttpMethod) ?: return null
        val literal = call.arguments.firstOrNull() as? JSLiteralExpression ?: return null
        val path = literal.stringValue?.takeIf { it.startsWith("/") } ?: return null
        val view = view(reference.qualifier) ?: return null
        return HonoRouteDefinition(method.uppercase(Locale.ROOT), path, view, call, literal)
    }

    private fun resolveView(expression: JSExpression): HonoRouterView? = when (expression) {
        is JSNewExpression ->
            if (HonoConstructorResolver.isHonoConstructor(expression.methodExpression)) {
                HonoRouterView(HonoRouter(expression), "/")
            } else {
                null
            }
        is JSParenthesizedExpression -> view(expression.innerExpression)
        is JSReferenceExpression -> followReference(expression)
        is JSCallExpression -> followCall(expression)
        else -> null
    }

    private fun followReference(reference: JSReferenceExpression): HonoRouterView? {
        if (reference.qualifier != null) return null
        val binding = HonoConstructorResolver.resolveLocalBinding(reference) ?: reference.resolve()
        return followBinding(binding)
    }

    private fun followBinding(binding: PsiElement?): HonoRouterView? {
        ProgressManager.checkCanceled()
        if (binding == null || visiting.put(binding, true) != null) return null
        return try {
            when (binding) {
                is JSVariable -> view(binding.initializer)
                is ES6ImportSpecifier -> followImportSpecifier(binding)
                is ES6ImportedBinding -> followDefaultImport(binding)
                is ES6ExportSpecifier -> followExportSpecifier(binding)
                is JSDefinitionExpression -> view(assignmentValue(binding))
                is ES6ExportDefaultAssignment -> view(binding.expression) ?: followBinding(binding.namedElement)
                else -> view(binding as? JSExpression)
            }
        } finally {
            visiting.remove(binding)
        }
    }

    private fun followImportSpecifier(specifier: ES6ImportSpecifier): HonoRouterView? {
        val file = resolveFromClause(specifier.declaration?.fromClause, specifier.containingFile)
        if (file != null) {
            findExportedView(file, HonoModuleSymbolResolver.normalizeExportName(specifier.referenceName))?.let { return it }
        }
        return followResolved(specifier.resolveOverAliases(hashSetOf()).mapNotNull { it.element })
    }

    private fun followDefaultImport(binding: ES6ImportedBinding): HonoRouterView? {
        if (binding.isNamespaceImport) return null
        val file = resolveFromClause(binding.declaration?.fromClause, binding.containingFile)
        if (file != null) {
            findExportedView(file, null)?.let { return it }
        }
        return followResolved(binding.findReferencedElements())
    }

    private fun followExportSpecifier(specifier: ES6ExportSpecifier): HonoRouterView? {
        val declaration = specifier.declaration
        if (declaration != null && declaration.isReExport) {
            val file = resolveFromClause(declaration.fromClause, specifier.containingFile)
            if (file != null) {
                val exportName = HonoModuleSymbolResolver.sourceExportName(specifier)
                findExportedView(file, exportName)?.let { return it }
            }
        }
        return followResolved(specifier.resolveOverAliases(hashSetOf()).mapNotNull { it.element })
    }

    private fun followResolved(candidates: Collection<PsiElement>): HonoRouterView? {
        val unique = candidates.mapNotNull { followBinding(it) }.distinct()
        return unique.singleOrNull()
    }

    private fun assignmentValue(definition: JSDefinitionExpression): JSExpression? {
        val assignment = definition.parent as? JSAssignmentExpression ?: return null
        return assignment.rOperand
    }

    private fun followCall(call: JSCallExpression): HonoRouterView? {
        val module = HonoSymbols.unquote(CommonJSUtil.getModulePathIfRequireCall(call))
        if (module != null) {
            val file = resolveModuleFile(call.containingFile, module) ?: return null
            return findExportedView(file, null)
        }
        val reference = call.methodExpression as? JSReferenceExpression ?: return null
        val name = reference.referenceName ?: return null
        val qualifier = view(reference.qualifier) ?: return null
        return when {
            name == "basePath" -> {
                val target = call.arguments.firstOrNull() as? JSLiteralExpression ?: return null
                val prefix = target.stringValue ?: return null
                HonoRouterView(qualifier.router, HonoPath.merge(qualifier.basePath, prefix), target)
            }
            name == "route" -> if (call.arguments.size >= 2) qualifier else null
            HonoSymbols.isTransparentChainMethod(name) -> qualifier
            else -> null
        }
    }

    internal fun resolveFromClause(
        fromClause: ES6FromClause?,
        from: PsiFile?,
        includeDeclarations: Boolean = false,
        preferDeclarations: Boolean = false,
    ): PsiFile? {
        if (fromClause == null || from == null) return null
        val specifier = HonoSymbols.unquote(fromClause.referenceText)
        resolveModuleFile(from, specifier, includeDeclarations, preferDeclarations)?.let { return it }
        val referenced = fromClause.resolveReferencedElements().mapNotNull { element ->
            (element as? PsiFile ?: element.containingFile)?.let(::canonicalFile)
        }.distinct()
        referenced.singleOrNull()?.let { return it }
        if (includeDeclarations) {
            return HonoPackageResolver.resolveNodeModulesEntry(from, specifier, preferDeclarations)?.let(::canonicalFile)
        }
        return null
    }

    internal fun resolveModuleFile(
        from: PsiFile,
        specifier: String?,
        includeDeclarations: Boolean = false,
        preferDeclarations: Boolean = false,
    ): PsiFile? {
        if (specifier == null || !(specifier.startsWith("./") || specifier.startsWith("../"))) return null
        var directory = from.originalFile.containingDirectory ?: return null
        val parts = specifier.split('/').filter { it.isNotEmpty() && it != "." }
        val preferDts = includeDeclarations && (preferDeclarations || HonoDeclarationSourceResolver.isDeclarationFile(from))
        for ((index, part) in parts.withIndex()) {
            when {
                part == ".." -> directory = directory.parentDirectory ?: return null
                index == parts.lastIndex -> {
                    val (stem, jsExt) = HonoPackageResolver.stripSingleJsExtension(part)
                    // For declaration/type imports, check the companion `.d.ts`/`.d.mts`/`.d.cts` before an explicit `.js`.
                    if (preferDts && jsExt != null) {
                        HonoPackageResolver.declarationSuffixForJsExtension(jsExt)?.let { dtsExt ->
                            directory.findFile("$stem$dtsExt")?.let { return it }
                        }
                    }
                    // An explicit runtime file can coexist with a same-stem entry point (app.cjs and app.ts).
                    directory.findFile(part)?.let { return it }
                    val matches = pickModuleMatch(directory, part, includeDeclarations, preferDts)
                    if (matches != null) return matches
                    if (includeDeclarations) {
                        val sub = directory.findSubdirectory(part) ?: return null
                        return pickModuleMatch(sub, "index", includeDeclarations = true, preferDts = preferDts)
                    }
                    return null
                }
                else -> directory = directory.findSubdirectory(part) ?: return null
            }
        }
        return null
    }

    private fun pickModuleMatch(
        directory: PsiDirectory,
        name: String,
        includeDeclarations: Boolean,
        preferDts: Boolean,
    ): PsiFile? {
        val candidates = HonoPackageResolver.declarationCandidates(name, includeDeclarations, preferDts)
        val matches = candidates.mapNotNull(directory::findFile).distinct()
        if (matches.size == 1) return matches.single()
        if (matches.isEmpty() || !preferDts) return null
        val typed = matches.filter { file ->
            HonoSymbols.isDeclarationFileName(file.name) || HonoPackageResolver.isTypeScriptFileName(file.name)
        }
        if (typed.size == 1) return typed.single()
        val tsOnly = typed.filter { !HonoSymbols.isDeclarationFileName(it.name) }
        if (tsOnly.size == 1) return tsOnly.single()
        val dtsOnly = typed.filter { HonoSymbols.isDeclarationFileName(it.name) }
        return dtsOnly.singleOrNull()
    }

    internal fun canonicalFile(file: PsiFile): PsiFile =
        file.originalFile.virtualFile?.let { PsiManager.getInstance(file.project).findFile(it) } ?: file

    private fun findExportedView(file: PsiFile, exportName: String?): HonoRouterView? {
        ProgressManager.checkCanceled()
        val psiFile = canonicalFile(file)
        if (exportName == null) {
            PsiTreeUtil.findChildrenOfType(psiFile, ES6ExportDefaultAssignment::class.java).forEach { assignment ->
                view(assignment.expression)?.let { return it }
                followBinding(assignment.namedElement)?.let { return it }
            }
            PsiTreeUtil.findChildrenOfType(psiFile, ES6ExportSpecifier::class.java).forEach { specifier ->
                if (specifier.declaredName == "default") {
                    followExportSpecifier(specifier)?.let { return it }
                }
            }
            return findCommonJsDefault(psiFile)
        }
        PsiTreeUtil.findChildrenOfType(psiFile, JSVariable::class.java).forEach { variable ->
            if (variable.name == exportName && HonoModuleSymbolResolver.isModuleExport(variable)) {
                view(variable.initializer)?.let { return it }
            }
        }
        PsiTreeUtil.findChildrenOfType(psiFile, ES6ExportSpecifier::class.java).forEach { specifier ->
            if (specifier.declaredName == exportName) {
                followExportSpecifier(specifier)?.let { return it }
            }
        }
        return null
    }

    private fun findCommonJsDefault(file: PsiFile): HonoRouterView? =
        HonoModuleSymbolResolver.findCommonJsDefaults(file).firstNotNullOfOrNull(::view)
}
