package io.github.darleywey.honoendpoints.analysis

import com.intellij.lang.ecmascript6.psi.ES6ImportCall
import com.intellij.lang.ecmascript6.psi.ES6ImportExportDeclaration.ImportExportPrefixKind
import com.intellij.lang.ecmascript6.psi.ES6ImportExportSpecifier.ImportExportSpecifierKind
import com.intellij.lang.ecmascript6.psi.ES6ImportSpecifier
import com.intellij.lang.ecmascript6.psi.ES6ImportSpecifierAlias
import com.intellij.lang.ecmascript6.psi.ES6ImportedBinding
import com.intellij.lang.javascript.frameworks.commonjs.CommonJSUtil
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSDestructuringElement
import com.intellij.lang.javascript.psi.JSDestructuringObject
import com.intellij.lang.javascript.psi.JSDestructuringProperty
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSFunction
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.lang.javascript.psi.ecma6.TypeScriptGenericOrMappedTypeParameter
import com.intellij.lang.javascript.psi.ecma6.TypeScriptInterface
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeAlias
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.lang.javascript.psi.impl.JSReferenceExpressionImpl
import com.intellij.lang.javascript.psi.resolve.JSResolveResult
import com.intellij.lang.javascript.psi.resolve.ResolveProcessor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.ResolveResult
import com.intellij.psi.ResolveState
import io.github.darleywey.honoendpoints.framework.HonoSymbols

/** Proves constructor origin from the resolved binding, not its local spelling. */
internal object HonoConstructorResolver {
    fun isHonoConstructor(constructor: JSExpression?): Boolean {
        ProgressManager.checkCanceled()
        val reference = constructor as? JSReferenceExpression ?: return false
        if (reference.qualifier != null) return false
        val result = reference.multiResolve(false).singleOrNull()?.takeIf { it.isValidResult } ?: return false
        return when (val resolved = result.element) {
            is ES6ImportSpecifier -> isNamedImport(resolved, "Hono", allowTypeOnly = false, HonoSymbols::isHonoModule)
            is ES6ImportSpecifierAlias -> importSpecifier(resolved)?.let {
                isNamedImport(it, "Hono", allowTypeOnly = false, HonoSymbols::isHonoModule)
            } == true
            is JSVariable -> isDestructuredRequire(resolved, "Hono", HonoSymbols::isHonoModule)
            is JSClass -> !resolved.isInterface && isImportedTarget(reference, resolved, result, "Hono", allowTypeOnly = false, HonoSymbols::isHonoModule)
            else -> false
        }
    }

    /** Proves [reference] resolves to [exportName] imported from a module accepted by [modulePredicate]. */
    fun isImportedSymbol(
        reference: JSReferenceExpression?,
        exportName: String,
        allowTypeOnly: Boolean,
        modulePredicate: (String?) -> Boolean,
        typeContext: Boolean = allowTypeOnly,
    ): Boolean {
        ProgressManager.checkCanceled()
        if (reference == null) return false
        val rawQualifier = reference.qualifier
        if (rawQualifier is ES6ImportCall) {
            if (!allowTypeOnly || reference.referenceName != exportName) return false
            val specifier = rawQualifier.stringArgument?.stringValue ?: return false
            return modulePredicate(specifier)
        }
        val qualifier = rawQualifier as? JSReferenceExpression
        if (qualifier != null) {
            if (qualifier.qualifier != null || reference.referenceName != exportName) return false
            val primary = resolveLocalBinding(qualifier, typeContext = typeContext)
            val ns = (primary ?: if (allowTypeOnly) resolveLocalBinding(qualifier, typeContext = !typeContext) else null) as? ES6ImportedBinding
                ?: return false
            if (!ns.isNamespaceImport) return false
            val declaration = ns.declaration ?: return false
            if (!isAllowedImportKind(declaration.importExportPrefixKind, allowTypeOnly)) return false
            return modulePredicate(HonoSymbols.unquote(declaration.fromClause?.referenceText))
        }
        if (reference.qualifier != null) return false
        val localBindings = resolveLocalBindings(reference, typeContext = typeContext)
        if (localBindings.isNotEmpty()) {
            val local = localBindings.singleOrNull() ?: return false
            return when (local) {
                is ES6ImportSpecifier -> isNamedImport(local, exportName, allowTypeOnly, modulePredicate)
                is JSVariable -> isDestructuredRequire(local, exportName, modulePredicate)
                else -> false
            }
        }
        val result = reference.multiResolve(false).singleOrNull()?.takeIf { it.isValidResult } ?: return false
        return when (val resolved = result.element) {
            is ES6ImportSpecifier -> isNamedImport(resolved, exportName, allowTypeOnly, modulePredicate)
            is ES6ImportSpecifierAlias -> importSpecifier(resolved)?.let {
                isNamedImport(it, exportName, allowTypeOnly, modulePredicate)
            } == true
            is JSVariable -> isDestructuredRequire(resolved, exportName, modulePredicate)
            else -> false
        }
    }

    private fun isAllowedImportKind(kind: ImportExportPrefixKind, allowTypeOnly: Boolean): Boolean =
        kind == ImportExportPrefixKind.IMPORT ||
            (allowTypeOnly && (kind == ImportExportPrefixKind.IMPORT_TYPE || kind == ImportExportPrefixKind.IMPORT_TYPE_OR_SIMPLE))

    internal fun importSpecifier(element: PsiElement?): ES6ImportSpecifier? = when (element) {
        is ES6ImportSpecifier -> element
        is ES6ImportSpecifierAlias -> element.findSpecifierElement() as? ES6ImportSpecifier
        else -> null
    }

    private fun isNamedImport(
        specifier: ES6ImportSpecifier,
        exportName: String,
        allowTypeOnly: Boolean,
        modulePredicate: (String?) -> Boolean,
    ): Boolean {
        if (specifier.referenceName != exportName) return false
        val specKind = specifier.specifierKind
        val allowedSpec = specKind == ImportExportSpecifierKind.IMPORT ||
            (allowTypeOnly && specKind == ImportExportSpecifierKind.IMPORT_TYPE)
        if (!allowedSpec) return false
        val declaration = specifier.declaration ?: return false
        if (!isAllowedImportKind(declaration.importExportPrefixKind, allowTypeOnly)) return false
        val fromClause = declaration.fromClause ?: return false
        return modulePredicate(HonoSymbols.unquote(fromClause.referenceText))
    }

    fun resolveLocalBinding(reference: JSReferenceExpression, typeContext: Boolean = false): PsiElement? =
        resolveLocalBindings(reference, typeContext).singleOrNull()

    private fun resolveLocalBindings(reference: JSReferenceExpression, typeContext: Boolean): Set<PsiElement> {
        if (reference.qualifier != null) return emptySet()
        val name = reference.referenceName ?: return emptySet()
        // Keep imports as bindings rather than following them to their exported types.
        val bindings = linkedSetOf<PsiElement>()
        val processor = object : ResolveProcessor(name, reference.element) {
            override fun execute(element: PsiElement, state: ResolveState): Boolean {
                ProgressManager.checkCanceled()
                val binding = importSpecifier(element) ?: element
                val bindingName = (binding as? ES6ImportSpecifier)?.declaredName ?: (binding as? PsiNamedElement)?.name
                if (bindingName != name) return true
                if (!matchesNamespace(binding, typeContext)) return true
                bindings += binding
                return false
            }
        }
        processor.setTypeContext(typeContext)
        processor.setForceImportsForPlace(true)
        JSReferenceExpressionImpl.doProcessLocalDeclarations(reference.element, null, processor, false, false, false)
        return bindings
    }

    private fun matchesNamespace(binding: PsiElement, typeContext: Boolean): Boolean = when (binding) {
        is TypeScriptTypeAlias, is TypeScriptInterface, is TypeScriptGenericOrMappedTypeParameter -> typeContext
        is JSVariable, is JSFunction -> !typeContext
        else -> true
    }

    private fun isImportedTarget(
        reference: JSReferenceExpression,
        target: PsiElement,
        result: ResolveResult,
        exportName: String,
        allowTypeOnly: Boolean,
        modulePredicate: (String?) -> Boolean,
    ): Boolean {
        val file = reference.containingFile ?: return false
        if (target.containingFile == file) return false
        // The type service may point past the import. Recover its lexical binding,
        // so local parameters, variables, and classes still shadow the import.
        val specifier = resolveLocalBinding(reference) as? ES6ImportSpecifier ?: return false
        if (!isNamedImport(specifier, exportName, allowTypeOnly, modulePredicate)) return false
        val origin = (result as? JSResolveResult)?.getES6Import() ?: return true
        if (origin.containingFile != file) return true
        val provenance = importSpecifier(origin) ?: return false
        return reference.manager.areElementsEquivalent(specifier, provenance)
    }

    private fun isDestructuredRequire(
        variable: JSVariable,
        exportName: String,
        modulePredicate: (String?) -> Boolean,
    ): Boolean {
        val property = variable.parent as? JSDestructuringProperty ?: return false
        if (property.name != exportName || property.computedPropertyName != null ||
            property.destructuringElement != variable || variable.initializer != null) {
            return false
        }
        val target = property.parent as? JSDestructuringObject ?: return false
        val declaration = target.parent as? JSDestructuringElement ?: return false
        val call = declaration.initializer as? JSCallExpression ?: return false
        if (!modulePredicate(CommonJSUtil.getModulePathIfRequireCall(call))) return false

        val requireReference = call.methodExpression as? JSReferenceExpression ?: return false
        return HonoModuleSymbolResolver.isGlobalSymbol(requireReference, "require", project = call.project)
    }
}
