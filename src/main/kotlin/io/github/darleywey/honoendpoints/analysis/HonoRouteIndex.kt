package io.github.darleywey.honoendpoints.analysis

import com.intellij.lang.ecmascript6.psi.ES6ExportDefaultAssignment
import com.intellij.lang.ecmascript6.psi.ES6ExportSpecifier
import com.intellij.lang.ecmascript6.psi.ES6ImportDeclaration
import com.intellij.lang.ecmascript6.psi.ES6ImportExportDeclaration.ImportExportPrefixKind
import com.intellij.lang.ecmascript6.psi.ES6ImportExportSpecifier.ImportExportSpecifierKind
import com.intellij.lang.javascript.JSXFileType
import com.intellij.lang.javascript.JSTokenTypes
import com.intellij.lang.javascript.JavaScriptFileType
import com.intellij.lang.javascript.TypeScriptFileType
import com.intellij.lang.javascript.TypeScriptJSXFileType
import com.intellij.lang.javascript.psi.JSAssignmentExpression
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSDefinitionExpression
import com.intellij.lang.javascript.psi.JSDestructuringElement
import com.intellij.lang.javascript.psi.JSDestructuringObject
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSFile
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.lang.javascript.psi.JSNewExpression
import com.intellij.lang.javascript.psi.JSParenthesizedExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.lang.javascript.psi.ecma6.TypeScriptInterface
import com.intellij.lang.javascript.psi.ecma6.TypeScriptType
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeAlias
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
import com.intellij.util.io.IOUtil
import com.intellij.util.io.KeyDescriptor
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import java.io.DataInput
import java.io.DataOutput
import java.util.IdentityHashMap
import java.util.Locale

data class HonoIndexEntry(
    val callOffsets: List<Int> = emptyList(),
    val exportedNames: List<String> = emptyList(),
    val exportsDefault: Boolean = false,
)

/**
 * Persists single-file lexical Hono candidates so project scans avoid loading unrelated JS/TS PSI.
 *
 * Cross-file resolution and shadowing checks still run in [HonoRouterResolver] on indexed hits only.
 */
class HonoRouteIndex : FileBasedIndexExtension<String, HonoIndexEntry>() {
    override fun getName(): ID<String, HonoIndexEntry> = NAME

    override fun getVersion(): Int = 3

    override fun dependsOnFileContent(): Boolean = true

    override fun getKeyDescriptor(): KeyDescriptor<String> = EnumeratorStringDescriptor.INSTANCE

    override fun getValueExternalizer(): DataExternalizer<HonoIndexEntry> = EXTERNALIZER

    override fun getInputFilter(): FileBasedIndex.InputFilter =
        object : DefaultFileTypeSpecificInputFilter(
            JavaScriptFileType,
            JSXFileType,
            TypeScriptFileType,
            TypeScriptJSXFileType,
        ) {
            override fun acceptInput(file: VirtualFile): Boolean {
                if (file.extension !in HonoSymbols.SOURCE_EXTENSIONS || "/node_modules/" in file.path) return false
                val name = file.name
                val lower = name.lowercase(Locale.ROOT)
                if (DECLARATION_SUFFIXES.any(lower::endsWith)) return false
                // Project-independent filename check only; content-root test directories are filtered at query time.
                return !HonoProjectScanner.isTestPath(name)
            }
        }

    override fun getIndexer(): DataIndexer<String, HonoIndexEntry, FileContent> = DataIndexer { inputData ->
        if (!mayReferenceHonoOrModule(inputData.contentAsText)) return@DataIndexer emptyMap()
        val file = inputData.psiFile as? JSFile ?: return@DataIndexer emptyMap()
        indexFile(file)
    }

    companion object {
        internal val NAME: ID<String, HonoIndexEntry> = ID.create("io.github.darleywey.honoendpoints.routeIndex")
        internal const val DIRECT_KEY = "D"
        internal const val ALIAS_DEFAULT_KEY = "A"
        private const val NAMED_PREFIX = "N:"
        private const val RELATIVE_DEFAULT_PREFIX = "R:"
        private val DECLARATION_SUFFIXES = listOf(".d.ts", ".d.mts", ".d.cts")
        private val CANDIDATE_TOKENS = listOf("hono", "route", "export") + HonoSymbols.HTTP_METHODS

        internal fun namedKey(name: String): String = "$NAMED_PREFIX$name"

        internal fun relativeDefaultKey(stem: String): String = "$RELATIVE_DEFAULT_PREFIX$stem"

        private fun isRelativeSpecifier(specifier: String): Boolean =
            specifier == "." || specifier == ".." || specifier.startsWith("./") || specifier.startsWith("../")

        internal fun moduleStem(specifier: String): String {
            val last = specifier.trimEnd('/').substringAfterLast('/')
            if (last.isEmpty() || last == "." || last == "..") return "."
            val dot = last.lastIndexOf('.')
            val base = if (dot > 0 && last.substring(dot + 1).lowercase(Locale.ROOT) in HonoSymbols.SOURCE_EXTENSIONS) {
                last.substring(0, dot)
            } else {
                last
            }
            return base.lowercase(Locale.ROOT)
        }

        internal fun fileStems(file: VirtualFile): Set<String> = buildSet {
            val stem = file.nameWithoutExtension.lowercase(Locale.ROOT)
            if (stem.isNotEmpty()) add(stem)
            if (stem == "index") {
                file.parent?.name?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let(::add)
                add(".")
            }
        }

        private fun indexFile(file: JSFile): Map<String, HonoIndexEntry> {
            val collector = FileCollector()
            file.accept(collector)
            return collector.buildEntries()
        }

        private fun mayReferenceHonoOrModule(text: CharSequence): Boolean {
            if (!text.contains("import") && !text.contains("require") && !(text.contains("export") && text.contains("from"))) {
                return false
            }
            return CANDIDATE_TOKENS.any { text.contains(it) }
        }

        private fun requireSpecifier(expression: JSExpression?): String? {
            val call = expression as? JSCallExpression ?: return null
            val reference = call.methodExpression as? JSReferenceExpression ?: return null
            if (reference.qualifier != null || reference.referenceName != "require") return null
            return (call.arguments.singleOrNull() as? JSLiteralExpression)?.stringValue
        }

        private fun rootKey(root: Root): String? = when (root) {
            Root.Direct -> DIRECT_KEY
            is Root.Import -> when {
                root.exportName != null -> namedKey(root.exportName)
                isRelativeSpecifier(root.specifier) -> relativeDefaultKey(moduleStem(root.specifier))
                root.commonJs -> null
                else -> ALIAS_DEFAULT_KEY
            }
        }

        private val EXTERNALIZER = object : DataExternalizer<HonoIndexEntry> {
            override fun save(out: DataOutput, value: HonoIndexEntry) {
                DataInputOutputUtil.writeINT(out, value.callOffsets.size)
                for (offset in value.callOffsets) DataInputOutputUtil.writeINT(out, offset)
                DataInputOutputUtil.writeINT(out, value.exportedNames.size)
                for (name in value.exportedNames) IOUtil.writeUTF(out, name)
                out.writeBoolean(value.exportsDefault)
            }

            override fun read(input: DataInput): HonoIndexEntry {
                val callOffsets = List(DataInputOutputUtil.readINT(input)) { DataInputOutputUtil.readINT(input) }
                val exportedNames = List(DataInputOutputUtil.readINT(input)) { IOUtil.readUTF(input) }
                return HonoIndexEntry(callOffsets, exportedNames, input.readBoolean())
            }
        }
    }

    private class FileCollector : PsiRecursiveElementWalkingVisitor() {
        private val honoConstructors = hashSetOf<String>()
        private val importedBindings = hashMapOf<String, MutableList<Root.Import>>()
        private val localOrigins = hashMapOf<String, MutableList<JSExpression>>()
        private val namedExports = mutableListOf<Pair<String, JSExpression?>>()
        private val defaultExports = mutableListOf<JSExpression>()
        private val localExportSpecs = mutableListOf<Pair<String, String?>>()
        private val reexportSpecs = mutableListOf<Pair<Root.Import, String?>>()
        private val candidateCalls = mutableListOf<Pair<Int, JSExpression>>()

        override fun visitElement(element: PsiElement) {
            if (element.firstChild == null || element is PsiWhiteSpace || element is PsiComment ||
                element is TypeScriptType || element is TypeScriptInterface || element is TypeScriptTypeAlias
            ) {
                return
            }
            ProgressManager.checkCanceled()
            when (element) {
                is ES6ImportDeclaration -> {
                    collectImport(element)
                    return
                }
                is JSDestructuringElement -> collectHonoRequire(element)
                is JSVariable -> collectVariable(element)
                is JSAssignmentExpression -> collectAssignment(element)
                is ES6ExportDefaultAssignment -> {
                    element.expression?.let(defaultExports::add)
                    (element.namedElement as? JSVariable)?.initializer?.let(defaultExports::add)
                }
                is ES6ExportSpecifier -> collectExportSpecifier(element)
                is JSCallExpression -> collectCandidateCall(element)
            }
            super.visitElement(element)
        }

        fun buildEntries(): Map<String, HonoIndexEntry> {
            if (candidateCalls.isEmpty() && namedExports.isEmpty() && defaultExports.isEmpty() &&
                localExportSpecs.isEmpty() && reexportSpecs.isEmpty()
            ) {
                return emptyMap()
            }
            val tracker = RootTracker(honoConstructors, importedBindings, localOrigins)
            val buckets = linkedMapOf<String, EntryBuilder>()
            fun bucket(key: String): EntryBuilder = buckets.getOrPut(key, ::EntryBuilder)
            fun recordExport(root: Root, exportedName: String?) {
                val key = rootKey(root) ?: return
                val target = bucket(key)
                if (exportedName != null) target.exportedNames += exportedName else target.exportsDefault = true
            }

            for ((offset, qualifier) in candidateCalls) {
                for (root in tracker.rootsOf(qualifier)) {
                    val key = rootKey(root) ?: continue
                    bucket(key).callOffsets += offset
                }
            }
            for ((name, initializer) in namedExports) {
                for (root in tracker.rootsOf(initializer)) recordExport(root, name)
            }
            for (expression in defaultExports) {
                for (root in tracker.rootsOf(expression)) recordExport(root, null)
            }
            for ((localName, exportedName) in localExportSpecs) {
                for (root in tracker.rootsOfName(localName)) recordExport(root, exportedName)
            }
            for ((importRef, exportedName) in reexportSpecs) {
                recordExport(importRef, exportedName)
            }
            return buckets.mapValues { (_, builder) -> builder.build() }
        }

        private fun addImport(localName: String, importRef: Root.Import) {
            importedBindings.getOrPut(localName, ::mutableListOf).add(importRef)
        }

        private fun addLocalOrigin(name: String, expression: JSExpression) {
            localOrigins.getOrPut(name, ::mutableListOf).add(expression)
        }

        private fun collectImport(declaration: ES6ImportDeclaration) {
            if (declaration.importExportPrefixKind != ImportExportPrefixKind.IMPORT) return
            val specifier = HonoSymbols.unquote(declaration.fromClause?.referenceText) ?: return
            if (HonoSymbols.isHonoModule(specifier)) {
                for (spec in declaration.importSpecifiers) {
                    if (spec.specifierKind == ImportExportSpecifierKind.IMPORT && spec.referenceName == "Hono") {
                        spec.declaredName?.let(honoConstructors::add)
                    }
                }
                return
            }
            for (binding in declaration.importedBindings) {
                if (binding.isNamespaceImport) continue
                val localName = binding.name ?: continue
                addImport(localName, Root.Import(specifier, null, commonJs = false))
            }
            for (spec in declaration.importSpecifiers) {
                if (spec.specifierKind != ImportExportSpecifierKind.IMPORT) continue
                val importedName = spec.referenceName ?: continue
                val localName = spec.declaredName ?: continue
                addImport(localName, Root.Import(specifier, importedName.takeIf { it != "default" }, commonJs = false))
            }
        }

        private fun collectHonoRequire(element: JSDestructuringElement) {
            val specifier = requireSpecifier(element.initializer) ?: return
            if (!HonoSymbols.isHonoModule(specifier)) return
            val destructuring = element.target as? JSDestructuringObject ?: return
            for (property in destructuring.properties) {
                if (property.name != "Hono" || property.computedPropertyName != null) continue
                val variable = property.destructuringElement as? JSVariable ?: continue
                if (variable.initializer != null) continue
                variable.name?.let(honoConstructors::add)
            }
        }

        private fun collectVariable(variable: JSVariable) {
            val name = variable.name ?: return
            val initializer = variable.initializer
            if (initializer != null) addLocalOrigin(name, initializer)
            if (isModuleExport(variable)) namedExports += name to initializer
        }

        private fun collectAssignment(assignment: JSAssignmentExpression) {
            val value = assignment.rOperand ?: return
            val left = assignment.lOperand
            val target = when (left) {
                is JSReferenceExpression -> left
                is JSDefinitionExpression -> left.expression as? JSReferenceExpression
                else -> null
            } ?: return
            val text = target.text
            if (text == "module.exports" || text == "exports") {
                defaultExports += value
            }
            if (target.qualifier == null) {
                target.referenceName?.let { addLocalOrigin(it, value) }
            }
        }

        private fun collectExportSpecifier(specifier: ES6ExportSpecifier) {
            if (isTypeOnlyExport(specifier)) return
            val declaration = specifier.declaration
            val exportedName = specifier.declaredName?.takeIf { it != "default" }
            if (declaration?.isReExport == true) {
                val module = HonoSymbols.unquote(declaration.fromClause?.referenceText) ?: return
                if (HonoSymbols.isHonoModule(module)) return
                val importedName = specifier.referenceName?.takeIf { it != "default" }
                reexportSpecs += Root.Import(module, importedName, commonJs = false) to exportedName
            } else {
                val localName = specifier.referenceName ?: return
                localExportSpecs += localName to exportedName
            }
        }

        private fun isTypeOnlyExport(specifier: ES6ExportSpecifier): Boolean {
            val declaration = specifier.declaration
            if (declaration != null && declaration.node.findChildByType(JSTokenTypes.TYPE_KEYWORD) != null) return true
            val typeToken = specifier.node.findChildByType(JSTokenTypes.TYPE_KEYWORD)?.psi ?: return false
            return typeToken != specifier.referenceNameElement && typeToken != specifier.alias?.nameIdentifier
        }

        private fun collectCandidateCall(call: JSCallExpression) {
            if (call is JSNewExpression) return
            val reference = call.methodExpression as? JSReferenceExpression ?: return
            val name = reference.referenceName ?: return
            val qualifier = reference.qualifier ?: return
            val nameOffset = reference.referenceNameElement?.textRange?.startOffset ?: return
            val literal = (call.arguments.firstOrNull() as? JSLiteralExpression)?.stringValue ?: return
            if ((name == "route" && call.arguments.size >= 2) ||
                (HonoSymbols.isHttpMethod(name) && literal.startsWith("/"))
            ) {
                candidateCalls += nameOffset to qualifier
            }
        }
    }

    private sealed interface Root {
        data object Direct : Root
        data class Import(val specifier: String, val exportName: String?, val commonJs: Boolean) : Root
    }

    private class EntryBuilder {
        val callOffsets = sortedSetOf<Int>()
        val exportedNames = sortedSetOf<String>()
        var exportsDefault = false

        fun build(): HonoIndexEntry = HonoIndexEntry(callOffsets.toList(), exportedNames.toList(), exportsDefault)
    }

    private class RootTracker(
        private val honoConstructors: Set<String>,
        private val importedBindings: Map<String, List<Root.Import>>,
        private val localOrigins: Map<String, List<JSExpression>>,
    ) {
        private val exprCache = IdentityHashMap<JSExpression, Set<Root>>()
        private val nameCache = hashMapOf<String, Set<Root>>()
        private val visitingExprs = IdentityHashMap<JSExpression, Int>()
        private val visitingNames = hashMapOf<String, Int>()
        private var depth = 0
        private var lowestCycleDepth = Int.MAX_VALUE

        fun rootsOf(expression: JSExpression?): Set<Root> {
            if (expression == null) return emptySet()
            return memoized(expression, exprCache, visitingExprs) {
                when (expression) {
                    is JSNewExpression -> {
                        val ref = expression.methodExpression as? JSReferenceExpression
                        if (ref != null && ref.qualifier == null && ref.referenceName in honoConstructors) {
                            setOf(Root.Direct)
                        } else {
                            emptySet()
                        }
                    }
                    is JSParenthesizedExpression -> rootsOf(expression.innerExpression)
                    is JSReferenceExpression -> if (expression.qualifier == null) {
                        expression.referenceName?.let(::rootsOfName).orEmpty()
                    } else {
                        emptySet()
                    }
                    is JSCallExpression -> rootsOfCall(expression)
                    else -> emptySet()
                }
            }
        }

        fun rootsOfName(name: String): Set<Root> = memoized(name, nameCache, visitingNames) {
            buildSet {
                importedBindings[name]?.let(::addAll)
                localOrigins[name]?.forEach { addAll(rootsOf(it)) }
            }
        }

        private inline fun <K> memoized(
            key: K,
            cache: MutableMap<K, Set<Root>>,
            visiting: MutableMap<K, Int>,
            compute: () -> Set<Root>,
        ): Set<Root> {
            ProgressManager.checkCanceled()
            cache[key]?.let { return it }
            visiting[key]?.let { seenDepth ->
                if (seenDepth < lowestCycleDepth) lowestCycleDepth = seenDepth
                return emptySet()
            }
            val currentDepth = depth++
            visiting[key] = currentDepth
            val outerLowest = lowestCycleDepth
            lowestCycleDepth = Int.MAX_VALUE
            val result = try {
                compute()
            } finally {
                visiting.remove(key)
                depth--
            }
            val innerLowest = lowestCycleDepth
            if (innerLowest >= currentDepth) {
                cache[key] = result
                lowestCycleDepth = outerLowest
            } else {
                lowestCycleDepth = minOf(outerLowest, innerLowest)
            }
            return result
        }

        private fun rootsOfCall(call: JSCallExpression): Set<Root> {
            val required = requireSpecifier(call)
            if (required != null) return setOf(Root.Import(required, null, commonJs = true))
            val ref = call.methodExpression as? JSReferenceExpression ?: return emptySet()
            val name = ref.referenceName ?: return emptySet()
            return when {
                name == "basePath" -> rootsOf(ref.qualifier)
                name == "route" -> if (call.arguments.size >= 2) rootsOf(ref.qualifier) else emptySet()
                HonoSymbols.isTransparentChainMethod(name) -> rootsOf(ref.qualifier)
                else -> emptySet()
            }
        }
    }
}
