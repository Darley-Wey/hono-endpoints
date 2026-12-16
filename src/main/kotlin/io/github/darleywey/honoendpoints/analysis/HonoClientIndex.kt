package io.github.darleywey.honoendpoints.analysis

import com.intellij.lang.javascript.JSXFileType
import com.intellij.lang.javascript.JavaScriptFileType
import com.intellij.lang.javascript.TypeScriptFileType
import com.intellij.lang.javascript.TypeScriptJSXFileType
import com.intellij.lang.javascript.psi.JSDestructuringProperty
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSFile
import com.intellij.lang.javascript.psi.JSIndexedPropertyAccessExpression
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.lang.javascript.psi.ecma6.TypeScriptIndexedAccessType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptLiteralType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptStringLiteralType
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.PsiWhiteSpace
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.DefaultFileTypeSpecificInputFilter
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileBasedIndexExtension
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.io.DataExternalizer
import com.intellij.util.io.DataInputOutputUtil
import com.intellij.util.io.EnumeratorStringDescriptor
import com.intellij.util.io.KeyDescriptor
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import java.io.DataInput
import java.io.DataOutput

/**
 * Indexes offsets of candidate Hono RPC terminal members (`$get`..`$head`, `$path`, `$url`)
 * across JS/TS files, including test files, so Find Usages avoids scanning unrelated PSI.
 *
 * Includes type-position accesses (e.g. `InferRequestType<typeof api.users.$post>` and
 * `AppClient['users']['$post']`). Origin provenance is verified lazily by [HonoClientResolver].
 */
class HonoClientIndex : FileBasedIndexExtension<String, List<Int>>() {
    override fun getName(): ID<String, List<Int>> = NAME

    override fun getVersion(): Int = 2

    override fun dependsOnFileContent(): Boolean = true

    override fun getKeyDescriptor(): KeyDescriptor<String> = EnumeratorStringDescriptor.INSTANCE

    override fun getValueExternalizer(): DataExternalizer<List<Int>> = EXTERNALIZER

    override fun getInputFilter(): FileBasedIndex.InputFilter =
        object : DefaultFileTypeSpecificInputFilter(
            JavaScriptFileType,
            JSXFileType,
            TypeScriptFileType,
            TypeScriptJSXFileType,
        ) {
            override fun acceptInput(file: VirtualFile): Boolean {
                if (file.extension !in HonoSymbols.SOURCE_EXTENSIONS || "/node_modules/" in file.path) return false
                return !HonoSymbols.isDeclarationFileName(file.name)
            }
        }

    override fun getIndexer(): DataIndexer<String, List<Int>, FileContent> = DataIndexer { inputData ->
        val text = inputData.contentAsText
        if (!mayContainRpcMember(text)) return@DataIndexer emptyMap()
        val file = inputData.psiFile as? JSFile ?: return@DataIndexer emptyMap()
        collectCandidateOffsets(file)
    }

    companion object {
        internal val NAME: ID<String, List<Int>> = ID.create("io.github.darleywey.honoendpoints.clientIndex")

        private fun mayContainRpcMember(text: CharSequence): Boolean {
            if (!text.contains('$')) return false
            return HonoSymbols.RPC_TERMINAL_MEMBERS.any { text.contains(it) }
        }

        internal fun collectCandidateOffsets(root: PsiElement, allowedMembers: Set<String>? = null): Map<String, List<Int>> {
            val buckets = linkedMapOf<String, MutableSet<Int>>()
            fun record(member: String?, anchor: PsiElement?) {
                if (member == null || anchor == null || !HonoSymbols.isRpcTerminalMember(member)) return
                if (allowedMembers != null && member !in allowedMembers) return
                buckets.getOrPut(member, ::sortedSetOf).add(anchor.textRange.startOffset)
            }
            root.accept(object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    if (element.firstChild == null || element is PsiWhiteSpace || element is PsiComment) return
                    ProgressManager.checkCanceled()
                    when (element) {
                        is JSReferenceExpression -> if (element.qualifier != null) {
                            record(element.referenceName, element.referenceNameElement)
                        }
                        is JSIndexedPropertyAccessExpression -> if (element.qualifier != null) {
                            record(staticStringLiteral(element.indexExpression), element.indexExpression)
                        }
                        is JSDestructuringProperty -> {
                            record(destructuringPropertyKey(element), destructuringKeyElement(element))
                        }
                        is TypeScriptIndexedAccessType -> {
                            val param = element.parameterTypeElement
                            record(staticTypeStringLiteral(param), param)
                        }
                    }
                    super.visitElement(element)
                }
            })
            return buckets.mapValues { (_, offsets) -> offsets.toList() }
        }

        private val EXTERNALIZER = object : DataExternalizer<List<Int>> {
            override fun save(out: DataOutput, value: List<Int>) {
                DataInputOutputUtil.writeINT(out, value.size)
                for (offset in value) DataInputOutputUtil.writeINT(out, offset)
            }

            override fun read(input: DataInput): List<Int> =
                List(DataInputOutputUtil.readINT(input)) { DataInputOutputUtil.readINT(input) }
        }
    }
}

internal fun staticStringLiteral(expression: JSExpression?): String? {
    if (expression is JSStringTemplateExpression) {
        if (expression.arguments.isNotEmpty()) return null
        return expression.stringValue ?: HonoSymbols.unquote(expression.text)
    }
    return (expression as? JSLiteralExpression)?.stringValue
}

internal fun staticTypeStringLiteral(type: PsiElement?): String? {
    val literal = type as? TypeScriptLiteralType ?: return null
    (literal as? TypeScriptStringLiteralType)?.innerText?.let { return it }
    return staticStringLiteral(literal.expression)
}

internal fun destructuringPropertyKey(property: JSDestructuringProperty): String? {
    if (property.isRest) return null
    val computed = property.computedPropertyName
    if (computed != null) {
        return staticStringLiteral(computed.expression) ?: computed.expressionAsPropertyName
    }
    return property.name
}

internal fun destructuringKeyElement(property: JSDestructuringProperty): PsiElement? {
    if (property.isRest) return null
    property.computedPropertyName?.expression?.let { return it }
    val first = property.firstChild ?: return null
    val variable = property.destructuringElement as? JSVariable
    if (variable != null && first == variable) return variable.nameIdentifier ?: variable
    return first
}
