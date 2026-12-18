package io.github.darleywey.honoendpoints.analysis

import com.intellij.lang.javascript.JSTokenTypes
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.ecma6.TypeScriptConditionalType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptFunctionType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptIndexedAccessType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptMappedType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptMappedTypeParameter
import com.intellij.lang.javascript.psi.ecma6.TypeScriptObjectType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptSingleType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTupleType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeAlias
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeOperator
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeParameter
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeofType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptUnionOrIntersectionType
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil

/**
 * Unwraps shape-preserving homomorphic mapped types (`{ [K in keyof T ...]: ... }`) and
 * conditional type wrappers (e.g. `NarrowClient<AppClient>`, `DeepReadonly<AppClient>`)
 * back to their underlying [HonoClientView], while rejecting non-client transformations.
 */
internal class HonoClientTypeShapeResolver(
    private val project: Project,
    private val owner: HonoClientResolver,
) {
    private var dualBranchEvals = 0

    fun resolveMappedType(type: TypeScriptMappedType, scope: ClientScope): HonoClientView? {
        val param = type.typeParameter ?: return null
        val sourceType = keyofOperand(param.typeElement) ?: return null
        val sourceView = owner.clientViewFromType(sourceType, scope) ?: return null
        val budget = intArrayOf(MAX_SHAPE_NODES)
        val nameType = param.nameType
        if (nameType != null && classifyMappedKey(nameType, param, 0, budget) != MappedKeyKind.PRESERVES) return null
        val resultType = type.resultTypeElement ?: return null
        val enclosingAlias = PsiTreeUtil.getParentOfType(type, TypeScriptTypeAlias::class.java)
        val sourceParamIndex = mappedSourceTypeParameterIndex(sourceType, enclosingAlias)
        val target = PreserveTarget.MappedIndex(sourceType, param, enclosingAlias, sourceParamIndex, scope)
        if (!preservesTarget(resultType, target, 0, budget)) return null
        return sourceView
    }

    fun resolveConditionalType(type: TypeScriptConditionalType, scope: ClientScope): HonoClientView? {
        val (checked, test) = unwrapConditionalPair(type.checkedType, type.testType)
        if (owner.clientViewFromType(checked, scope) == null) return null
        return when (classifyConditionalBranch(test, type.typeIfTrue)) {
            ConditionalBranch.TRUE_BRANCH -> owner.clientViewFromType(type.typeIfTrue, scope)
            ConditionalBranch.FALSE_BRANCH -> owner.clientViewFromType(type.typeIfFalse, scope)
            ConditionalBranch.BOTH_BRANCHES -> {
                if (dualBranchEvals >= MAX_DUAL_BRANCH_EVALS) return null
                dualBranchEvals++
                val trueView = owner.clientViewFromType(type.typeIfTrue, scope) ?: return null
                val falseView = owner.clientViewFromType(type.typeIfFalse, scope)
                if (trueView == falseView) trueView else null
            }
            ConditionalBranch.REJECT -> null
        }
    }

    private enum class MappedKeyKind { PRESERVES, NEVER, OTHER }

    private enum class ConditionalBranch { TRUE_BRANCH, FALSE_BRANCH, BOTH_BRANCHES, REJECT }

    private sealed interface PreserveTarget {
        data class MappedIndex(
            val sourceType: PsiElement,
            val param: TypeScriptMappedTypeParameter,
            val enclosingAlias: TypeScriptTypeAlias?,
            val sourceParamIndex: Int?,
            val scope: ClientScope,
        ) : PreserveTarget

        data class TypeParam(
            val enclosingAlias: TypeScriptTypeAlias,
            val param: TypeScriptTypeParameter,
        ) : PreserveTarget
    }

    private fun classifyConditionalBranch(test: PsiElement?, typeIfTrue: PsiElement?): ConditionalBranch = when {
        isFunctionTestType(test) -> if (isNeverType(typeIfTrue)) ConditionalBranch.REJECT else ConditionalBranch.FALSE_BRANCH
        isObjectLikeTestType(test) -> ConditionalBranch.TRUE_BRANCH
        isNeverOrNullishTestType(test) -> ConditionalBranch.FALSE_BRANCH
        else -> ConditionalBranch.BOTH_BRANCHES
    }

    private fun keyofOperand(type: PsiElement?): PsiElement? {
        val operator = HonoClientResolver.unwrapTypeElement(type) as? TypeScriptTypeOperator ?: return null
        if (operator.node.findChildByType(JSTokenTypes.KEYOF_KEYWORD) == null) return null
        return operator.operatorType
    }

    private fun classifyMappedKey(
        type: PsiElement?,
        param: TypeScriptMappedTypeParameter,
        depth: Int,
        budget: IntArray,
    ): MappedKeyKind {
        if (type == null || depth > MAX_SHAPE_DEPTH || budget[0] <= 0) return MappedKeyKind.OTHER
        budget[0]--
        ProgressManager.checkCanceled()
        return when (val unwrapped = HonoClientResolver.unwrapTypeElement(type)) {
            is TypeScriptSingleType -> {
                if (isNeverType(unwrapped)) return MappedKeyKind.NEVER
                val ref = unwrapped.typeReference() ?: return MappedKeyKind.OTHER
                if (unwrapped.typeArguments.isEmpty() && resolvesToMappedParam(ref, param)) {
                    return MappedKeyKind.PRESERVES
                }
                if (unwrapped.typeArguments.size == 2) {
                    if (HonoModuleSymbolResolver.isGlobalSymbol(ref, "Extract", typeContext = true, project = project)) {
                        if (isNeverType(unwrapped.typeArguments[1])) return MappedKeyKind.NEVER
                        return classifyMappedKey(unwrapped.typeArguments[0], param, depth + 1, budget)
                    }
                    if (HonoModuleSymbolResolver.isGlobalSymbol(ref, "Exclude", typeContext = true, project = project)) {
                        if (dropsAllMappedKeys(unwrapped.typeArguments[1], param, depth + 1, budget)) return MappedKeyKind.NEVER
                        return classifyMappedKey(unwrapped.typeArguments[0], param, depth + 1, budget)
                    }
                }
                MappedKeyKind.OTHER
            }
            is TypeScriptConditionalType -> {
                val trueKind = classifyMappedKey(unwrapped.typeIfTrue, param, depth + 1, budget)
                val falseKind = classifyMappedKey(unwrapped.typeIfFalse, param, depth + 1, budget)
                when {
                    trueKind == MappedKeyKind.OTHER || falseKind == MappedKeyKind.OTHER -> MappedKeyKind.OTHER
                    trueKind == MappedKeyKind.PRESERVES || falseKind == MappedKeyKind.PRESERVES -> MappedKeyKind.PRESERVES
                    else -> MappedKeyKind.NEVER
                }
            }
            else -> MappedKeyKind.OTHER
        }
    }

    private fun dropsAllMappedKeys(
        excluded: PsiElement?,
        param: TypeScriptMappedTypeParameter,
        depth: Int,
        budget: IntArray,
    ): Boolean {
        if (excluded == null || depth > MAX_SHAPE_DEPTH || budget[0] <= 0) return false
        budget[0]--
        ProgressManager.checkCanceled()
        return when (val unwrapped = HonoClientResolver.unwrapTypeElement(excluded)) {
            is TypeScriptUnionOrIntersectionType ->
                !unwrapped.isIntersectionType && unwrapped.types.any { dropsAllMappedKeys(it, param, depth + 1, budget) }
            is TypeScriptSingleType -> {
                if (unwrapped.typeArguments.isNotEmpty()) return false
                val text = unwrapped.text?.trim()
                if (text == "any" || text == "unknown") return true
                val ref = unwrapped.typeReference() ?: return false
                resolvesToMappedParam(ref, param) ||
                    HonoModuleSymbolResolver.isGlobalSymbol(ref, "PropertyKey", typeContext = true, project = project)
            }
            else -> false
        }
    }

    private fun preservesTarget(
        type: PsiElement?,
        target: PreserveTarget,
        depth: Int,
        budget: IntArray,
    ): Boolean {
        if (type == null || depth > MAX_SHAPE_DEPTH || budget[0] <= 0) return false
        budget[0]--
        ProgressManager.checkCanceled()
        return when (val unwrapped = HonoClientResolver.unwrapTypeElement(type)) {
            is TypeScriptIndexedAccessType ->
                target is PreserveTarget.MappedIndex &&
                    isMappedSourceIndexAccess(unwrapped, target.sourceType, target.param, target.scope)
            is TypeScriptUnionOrIntersectionType ->
                unwrapped.isIntersectionType && unwrapped.types.any {
                    preservesTarget(it, target, depth + 1, budget)
                }
            is TypeScriptMappedType ->
                target is PreserveTarget.TypeParam && preservesMappedAliasBody(unwrapped, target, depth, budget)
            is TypeScriptSingleType -> preservesSingleTypeTarget(unwrapped, target, depth, budget)
            is TypeScriptConditionalType -> preservesConditionalTarget(unwrapped, target, depth, budget)
            else -> false
        }
    }

    private fun preservesSingleTypeTarget(
        type: TypeScriptSingleType,
        target: PreserveTarget,
        depth: Int,
        budget: IntArray,
    ): Boolean {
        val ref = type.typeReference() ?: return false
        val args = type.typeArguments
        if (owner.isClientTypeWrapper(ref, args.size)) {
            return preservesTarget(args[0], target, depth + 1, budget)
        }
        if (target is PreserveTarget.TypeParam && args.isEmpty()) {
            val resolved = owner.resolveTypeDeclaration(ref)
            return resolved != null && sameElement(ref, resolved, target.param)
        }
        val resolved = owner.resolveTypeDeclaration(ref) as? TypeScriptTypeAlias ?: return false
        if (target is PreserveTarget.MappedIndex && target.enclosingAlias != null && target.sourceParamIndex != null &&
            sameElement(ref, resolved, target.enclosingAlias)
        ) {
            val arg = args.getOrNull(target.sourceParamIndex) ?: return false
            return preservesTarget(arg, target, depth + 1, budget)
        }
        if (resolved.typeParameters.isNotEmpty() && args.isNotEmpty()) {
            val limit = minOf(args.size, resolved.typeParameters.size)
            for (i in 0 until limit) {
                if (budget[0] <= 0) return false
                if (!preservesTarget(args[i], target, depth + 1, budget)) continue
                val helperParam = resolved.typeParameters[i]
                val preserved = owner.withVisiting(resolved) {
                    preservesTarget(
                        resolved.typeDeclaration,
                        PreserveTarget.TypeParam(resolved, helperParam),
                        depth + 1,
                        budget,
                    )
                }
                if (preserved == true) return true
            }
        }
        return false
    }

    private fun preservesMappedAliasBody(
        mapped: TypeScriptMappedType,
        target: PreserveTarget.TypeParam,
        depth: Int,
        budget: IntArray,
    ): Boolean {
        val param = mapped.typeParameter ?: return false
        val sourceType = keyofOperand(param.typeElement) ?: return false
        val sourceSingle = HonoClientResolver.unwrapTypeElement(sourceType) as? TypeScriptSingleType ?: return false
        if (sourceSingle.typeArguments.isNotEmpty()) return false
        val sourceRef = sourceSingle.typeReference() ?: return false
        val resolved = owner.resolveTypeDeclaration(sourceRef) ?: return false
        if (!sameElement(sourceRef, resolved, target.param)) return false
        val nameType = param.nameType
        if (nameType != null && classifyMappedKey(nameType, param, depth + 1, budget) != MappedKeyKind.PRESERVES) return false
        val paramIndex = target.enclosingAlias.typeParameters
            .indexOfFirst { sameElement(sourceRef, it, target.param) }
            .takeIf { it >= 0 }
        val nested = PreserveTarget.MappedIndex(sourceType, param, target.enclosingAlias, paramIndex, ClientScope.EMPTY)
        return preservesTarget(mapped.resultTypeElement, nested, depth + 1, budget)
    }

    private fun preservesConditionalTarget(
        conditional: TypeScriptConditionalType,
        target: PreserveTarget,
        depth: Int,
        budget: IntArray,
    ): Boolean {
        val (checked, test) = unwrapConditionalPair(conditional.checkedType, conditional.testType)
        val matchesChecked = when (target) {
            is PreserveTarget.MappedIndex -> isMappedSourceIndexAccess(checked, target.sourceType, target.param, target.scope)
            is PreserveTarget.TypeParam -> preservesTarget(checked, target, depth + 1, budget)
        }
        if (!matchesChecked) return false
        return when (classifyConditionalBranch(test, conditional.typeIfTrue)) {
            ConditionalBranch.TRUE_BRANCH -> preservesTarget(conditional.typeIfTrue, target, depth + 1, budget)
            ConditionalBranch.FALSE_BRANCH -> preservesTarget(conditional.typeIfFalse, target, depth + 1, budget)
            ConditionalBranch.BOTH_BRANCHES ->
                preservesTarget(conditional.typeIfTrue, target, depth + 1, budget) &&
                    preservesTarget(conditional.typeIfFalse, target, depth + 1, budget)
            ConditionalBranch.REJECT -> false
        }
    }

    private fun resolvesToMappedParam(ref: JSReferenceExpression, param: TypeScriptMappedTypeParameter): Boolean {
        if (ref.qualifier != null || ref.referenceName != param.name) return false
        val resolved = owner.resolveTypeDeclaration(ref) ?: return false
        return sameElement(ref, resolved, param)
    }

    private fun mappedSourceTypeParameterIndex(sourceType: PsiElement, enclosingAlias: TypeScriptTypeAlias?): Int? {
        if (enclosingAlias == null) return null
        val single = HonoClientResolver.unwrapTypeElement(sourceType) as? TypeScriptSingleType ?: return null
        if (single.typeArguments.isNotEmpty()) return null
        val ref = single.typeReference() ?: return null
        val resolved = owner.resolveTypeDeclaration(ref) as? TypeScriptTypeParameter ?: return null
        return enclosingAlias.typeParameters
            .indexOfFirst { sameElement(ref, it, resolved) }
            .takeIf { it >= 0 }
    }

    private fun isMappedSourceIndexAccess(
        type: PsiElement?,
        sourceType: PsiElement,
        param: TypeScriptMappedTypeParameter,
        scope: ClientScope,
    ): Boolean {
        val indexed = HonoClientResolver.unwrapTypeElement(type) as? TypeScriptIndexedAccessType ?: return false
        val paramType = HonoClientResolver.unwrapTypeElement(indexed.parameterTypeElement) as? TypeScriptSingleType ?: return false
        if (paramType.typeArguments.isNotEmpty()) return false
        val paramRef = paramType.typeReference() ?: return false
        if (!resolvesToMappedParam(paramRef, param)) return false
        return isSameTypeReference(indexed.ownerTypeElement, sourceType, scope)
    }

    private fun isSameTypeReference(
        left: PsiElement?,
        right: PsiElement?,
        scope: ClientScope,
        depth: Int = 0,
    ): Boolean {
        if (depth > MAX_SHAPE_DEPTH) return false
        val a = HonoClientResolver.unwrapTypeElement(left) ?: return false
        val b = HonoClientResolver.unwrapTypeElement(right) ?: return false
        if (a === b) return true
        return when {
            a is TypeScriptSingleType && b is TypeScriptSingleType -> {
                val aRef = a.typeReference() ?: return false
                val bRef = b.typeReference() ?: return false
                val aDecl = owner.resolveTypeDeclaration(aRef) ?: return false
                val bDecl = owner.resolveTypeDeclaration(bRef) ?: return false
                if (!sameElement(aRef, aDecl, bDecl)) return false
                val aArgs = a.typeArguments
                val bArgs = b.typeArguments
                aArgs.size == bArgs.size && aArgs.indices.all { isSameTypeReference(aArgs[it], bArgs[it], scope, depth + 1) }
            }
            a is TypeScriptTypeofType && b is TypeScriptTypeofType -> {
                val aRef = HonoClientResolver.unwrapExpression(a.expression) as? JSReferenceExpression ?: return false
                val bRef = HonoClientResolver.unwrapExpression(b.expression) as? JSReferenceExpression ?: return false
                val aVar = owner.resolveTypeofVariable(aRef)
                val bVar = owner.resolveTypeofVariable(bRef)
                if (aVar != null && bVar != null) {
                    sameElement(aRef, aVar, bVar)
                } else {
                    val aView = owner.clientView(a.expression, scope)
                    aView != null && aView == owner.clientView(b.expression, scope)
                }
            }
            a is TypeScriptIndexedAccessType && b is TypeScriptIndexedAccessType ->
                staticTypeStringLiteral(a.parameterTypeElement)?.let { it == staticTypeStringLiteral(b.parameterTypeElement) } == true &&
                    isSameTypeReference(a.ownerTypeElement, b.ownerTypeElement, scope, depth + 1)
            else -> false
        }
    }

    private fun unwrapConditionalPair(checked: PsiElement?, test: PsiElement?): Pair<PsiElement?, PsiElement?> {
        var c = HonoClientResolver.unwrapTypeElement(checked)
        var t = HonoClientResolver.unwrapTypeElement(test)
        while (c is TypeScriptTupleType && t is TypeScriptTupleType) {
            val cSingle = c.elements.singleOrNull() ?: break
            val tSingle = t.elements.singleOrNull() ?: break
            c = HonoClientResolver.unwrapTypeElement(cSingle)
            t = HonoClientResolver.unwrapTypeElement(tSingle)
        }
        return c to t
    }

    private fun isNeverType(type: PsiElement?): Boolean {
        val unwrapped = HonoClientResolver.unwrapTypeElement(type) as? TypeScriptSingleType ?: return false
        return unwrapped.typeArguments.isEmpty() && unwrapped.text?.trim() == "never"
    }

    private fun isFunctionTestType(type: PsiElement?): Boolean = when (val unwrapped = HonoClientResolver.unwrapTypeElement(type)) {
        is TypeScriptFunctionType -> true
        is TypeScriptSingleType -> unwrapped.typeArguments.isEmpty() &&
            HonoModuleSymbolResolver.isGlobalSymbol(unwrapped.typeReference(), "Function", typeContext = true, project = project)
        else -> false
    }

    private fun isObjectLikeTestType(type: PsiElement?): Boolean {
        val unwrapped = HonoClientResolver.unwrapTypeElement(type) ?: return false
        if (unwrapped is TypeScriptObjectType) return unwrapped.typeMembers.isEmpty()
        if (unwrapped !is TypeScriptSingleType) return false
        if (unwrapped.typeArguments.isEmpty() && unwrapped.text?.trim() == "object") return true
        val ref = unwrapped.typeReference() ?: return false
        if (unwrapped.typeArguments.size != 2 ||
            !HonoModuleSymbolResolver.isGlobalSymbol(ref, "Record", typeContext = true, project = project)
        ) {
            return false
        }
        val valueType = HonoClientResolver.unwrapTypeElement(unwrapped.typeArguments[1])?.text?.trim()
        return valueType == "any" || valueType == "unknown"
    }

    private fun isNeverOrNullishTestType(type: PsiElement?): Boolean = when (val unwrapped = HonoClientResolver.unwrapTypeElement(type)) {
        is TypeScriptUnionOrIntersectionType ->
            !unwrapped.isIntersectionType && unwrapped.types.isNotEmpty() && unwrapped.types.all(::isNeverOrNullishTestType)
        is TypeScriptSingleType -> unwrapped.typeArguments.isEmpty() && unwrapped.text?.trim() in NULLISH_OR_NEVER_TYPES
        else -> false
    }

    private fun sameElement(anchor: PsiElement, left: PsiElement, right: PsiElement): Boolean =
        left == right || anchor.manager.areElementsEquivalent(left, right)

    companion object {
        private const val MAX_SHAPE_DEPTH = 16
        private const val MAX_SHAPE_NODES = 256
        private const val MAX_DUAL_BRANCH_EVALS = 64
        private val NULLISH_OR_NEVER_TYPES = setOf("never", "null", "undefined", "void")
    }
}
