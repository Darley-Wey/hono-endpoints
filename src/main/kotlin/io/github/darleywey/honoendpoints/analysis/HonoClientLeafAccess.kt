package io.github.darleywey.honoendpoints.analysis

import com.intellij.lang.javascript.psi.JSDestructuringProperty
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSFunction
import com.intellij.lang.javascript.psi.JSIndexedPropertyAccessExpression
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.lang.javascript.psi.ecma6.TypeScriptIndexedAccessType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptLiteralType
import com.intellij.openapi.util.TextRange
import com.intellij.psi.ElementManipulators
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil

/** Canonical syntactic representation of a PSI leaf positioned on a candidate Hono RPC member or segment. */
internal sealed interface HonoClientLeafAccess {
    val key: String

    fun anchor(): Pair<PsiElement, TextRange>

    data class Reference(val reference: JSReferenceExpression, override val key: String) : HonoClientLeafAccess {
        override fun anchor(): Pair<PsiElement, TextRange> {
            val nameElement = reference.referenceNameElement ?: reference
            return reference to nameElement.textRange.shiftLeft(reference.textRange.startOffset)
        }
    }

    data class Indexed(
        val indexed: JSIndexedPropertyAccessExpression,
        val index: JSExpression,
        override val key: String,
    ) : HonoClientLeafAccess {
        override fun anchor(): Pair<PsiElement, TextRange> = index to ElementManipulators.getValueTextRange(index)
    }

    data class IndexedType(
        val indexedType: TypeScriptIndexedAccessType,
        val param: PsiElement,
        override val key: String,
    ) : HonoClientLeafAccess {
        override fun anchor(): Pair<PsiElement, TextRange> {
            val range = ElementManipulators.getValueTextRange(param).takeIf { !it.isEmpty }
                ?: TextRange(0, param.textLength)
            return param to range
        }
    }

    data class Destructuring(val property: JSDestructuringProperty, override val key: String) : HonoClientLeafAccess {
        override fun anchor(): Pair<PsiElement, TextRange> {
            val computedExpr = property.computedPropertyName?.expression
            if (computedExpr != null) {
                return computedExpr to ElementManipulators.getValueTextRange(computedExpr)
            }
            val element = destructuringKeyElement(property) ?: property
            val range = if (element is JSLiteralExpression) ElementManipulators.getValueTextRange(element)
            else TextRange(0, element.textLength)
            return element to range
        }
    }

    companion object {
        /** Fast syntax-only filter for `GotoDeclarationHandler` before building any resolver state. */
        fun isCandidateLeaf(leaf: PsiElement): Boolean {
            val parent = leaf.parent ?: return false
            return when (parent) {
                is JSReferenceExpression -> parent.qualifier != null && parent.referenceNameElement == leaf
                is JSLiteralExpression -> parent.parent is JSIndexedPropertyAccessExpression ||
                    parent.parent is TypeScriptLiteralType ||
                    parent.parent?.parent is JSDestructuringProperty
                is TypeScriptLiteralType -> parent.parent is TypeScriptIndexedAccessType
                is JSDestructuringProperty -> !parent.isRest
                is JSVariable -> (parent.parent as? JSDestructuringProperty)?.isRest == false &&
                    parent.nameIdentifier == leaf
                else -> false
            }
        }

        fun parse(leaf: PsiElement): HonoClientLeafAccess? {
            val parent = leaf.parent ?: return null
            if (parent is JSReferenceExpression && parent.referenceNameElement == leaf && parent.qualifier != null) {
                val name = parent.referenceName ?: return null
                return Reference(parent, name)
            }
            val literal = parent as? JSLiteralExpression
            if (literal != null) {
                val indexed = literal.parent as? JSIndexedPropertyAccessExpression
                if (indexed != null && indexed.indexExpression == literal && indexed.qualifier != null) {
                    val key = staticStringLiteral(literal) ?: return null
                    return Indexed(indexed, literal, key)
                }
                parseIndexedType(literal.parent as? TypeScriptLiteralType)?.let { return it }
                val computed = PsiTreeUtil.getParentOfType(literal, JSDestructuringProperty::class.java, true, JSFunction::class.java)
                if (computed != null && computed.computedPropertyName?.expression == literal) {
                    return parseDestructuring(computed)
                }
                return null
            }
            parseIndexedType(parent as? TypeScriptLiteralType)?.let { return it }
            if (parent is JSDestructuringProperty && destructuringKeyElement(parent) == leaf) {
                return parseDestructuring(parent)
            }
            if (parent is JSVariable && parent.nameIdentifier == leaf) {
                val prop = parent.parent as? JSDestructuringProperty
                if (prop != null && destructuringKeyElement(prop) == leaf) {
                    return parseDestructuring(prop)
                }
            }
            return null
        }

        private fun parseIndexedType(literalType: TypeScriptLiteralType?): IndexedType? {
            val indexedType = literalType?.parent as? TypeScriptIndexedAccessType ?: return null
            if (indexedType.parameterTypeElement != literalType) return null
            val key = staticTypeStringLiteral(literalType) ?: return null
            return IndexedType(indexedType, literalType, key)
        }

        private fun parseDestructuring(property: JSDestructuringProperty): Destructuring? {
            if (property.isRest) return null
            val key = destructuringPropertyKey(property) ?: return null
            return Destructuring(property, key)
        }
    }
}
