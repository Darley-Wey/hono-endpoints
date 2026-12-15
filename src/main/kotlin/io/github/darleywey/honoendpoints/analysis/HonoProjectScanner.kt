package io.github.darleywey.honoendpoints.analysis

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.lang.typescript.tsconfig.TypeScriptConfig
import com.intellij.lang.typescript.tsconfig.TypeScriptConfigUtil
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.roots.TestSourcesFilter
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.ProjectScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.util.Processor
import com.intellij.util.indexing.FileBasedIndex
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import io.github.darleywey.honoendpoints.model.HonoEndpoint
import io.github.darleywey.honoendpoints.model.HonoEndpointGroup
import io.github.darleywey.honoendpoints.model.HonoRouteGraph
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Discovers Hono routes through PSI references and composes mounted child paths.
 */
object HonoProjectScanner {
    private val TOP_LEVEL_TEST_DIRECTORIES = setOf("test", "tests")
    private const val TESTS_DIRECTORY = "__tests__"
    private val TEST_FILE_SUFFIXES = listOf(".test", ".spec")
    private val ALIAS_WORD = Regex("[A-Za-z0-9_]+")

    fun scanProject(project: Project): List<HonoEndpointGroup> = scanGraph(project).groups

    internal fun scanGraph(project: Project): HonoRouteGraph {
        if (project.isDisposed || DumbService.isDumb(project)) return HonoRouteGraph()
        val resolver = HonoRouterResolver()
        val psiManager = PsiManager.getInstance(project)
        val fileIndex = ProjectRootManager.getInstance(project).fileIndex
        val offsetsByFile = indexedCallOffsets(project, psiManager, fileIndex)
        val builder = HonoRouteGraphBuilder(resolver)
        for ((virtualFile, offsets) in offsetsByFile.entries.sortedBy { it.key.path }) {
            ProgressManager.checkCanceled()
            val file = psiManager.findFile(virtualFile) ?: continue
            builder.collect(file, offsets.sorted())
        }
        return builder.build()
    }

    fun scanFile(file: PsiFile): List<HonoEndpoint> {
        if (DumbService.isDumb(file.project)) return emptyList()
        val resolver = HonoRouterResolver()
        val builder = HonoRouteGraphBuilder(resolver)
        builder.collect(file)
        return builder.build().endpoints
            .filter { it.source.containingFile == file }
            .sortedBy { it.source.textRange.endOffset }
    }

    internal fun isProjectSource(
        project: Project,
        file: VirtualFile,
        index: ProjectFileIndex = ProjectRootManager.getInstance(project).fileIndex,
    ): Boolean {
        if (file.extension !in HonoSymbols.SOURCE_EXTENSIONS || "/node_modules/" in file.path) return false
        return index.isInContent(file) && !index.isExcluded(file) && !isTestFile(project, file, index)
    }

    internal fun isTestFile(
        project: Project,
        file: VirtualFile,
        index: ProjectFileIndex = ProjectRootManager.getInstance(project).fileIndex,
    ): Boolean {
        if (TestSourcesFilter.isTestSources(file, project)) return true
        val root = index.getContentRootForFile(file, false)
        val relativePath = root?.let { VfsUtilCore.getRelativePath(file, it) } ?: file.name
        return isTestPath(relativePath)
    }

    internal fun isTestPath(relativePath: String): Boolean {
        val segments = relativePath.split('/').filter { it.isNotEmpty() }
        val fileName = segments.lastOrNull()?.lowercase(Locale.ROOT) ?: return false
        val directories = segments.dropLast(1).map { it.lowercase(Locale.ROOT) }
        if (directories.firstOrNull() in TOP_LEVEL_TEST_DIRECTORIES) return true
        if (TESTS_DIRECTORY in directories) return true
        val stem = fileName.substringBeforeLast('.', missingDelimiterValue = "")
        return TEST_FILE_SUFFIXES.any(stem::endsWith)
    }

    internal fun indexedCallOffsets(project: Project): Map<VirtualFile, Set<Int>> {
        if (project.isDisposed || DumbService.isDumb(project)) return emptyMap()
        return indexedCallOffsets(
            project,
            PsiManager.getInstance(project),
            ProjectRootManager.getInstance(project).fileIndex,
        )
    }

    private fun indexedCallOffsets(
        project: Project,
        psiManager: PsiManager,
        fileIndex: ProjectFileIndex,
    ): Map<VirtualFile, Set<Int>> {
        val index = FileBasedIndex.getInstance()
        val scope = ProjectScope.getContentScope(project)
        val offsetsByFile = hashMapOf<VirtualFile, MutableSet<Int>>()
        val visitedKeys = hashSetOf<String>()
        val queue = ArrayDeque<String>()
        val defaultExportFiles = hashSetOf<VirtualFile>()

        fun enqueue(key: String) {
            if (visitedKeys.add(key)) queue.addLast(key)
        }

        fun visitEntry(file: VirtualFile, entry: HonoIndexEntry) {
            if (entry.callOffsets.isNotEmpty()) {
                offsetsByFile.getOrPut(file, ::hashSetOf).addAll(entry.callOffsets)
            }
            for (name in entry.exportedNames) {
                enqueue(HonoRouteIndex.namedKey(name))
            }
            if (entry.exportsDefault && defaultExportFiles.add(file)) {
                for (stem in HonoRouteIndex.fileStems(file)) {
                    enqueue(HonoRouteIndex.relativeDefaultKey(stem))
                }
            }
        }

        fun processSourceEntries(key: String, action: (VirtualFile, HonoIndexEntry) -> Unit) {
            index.processValues(HonoRouteIndex.NAME, key, null, { file, entry ->
                ProgressManager.checkCanceled()
                if (isProjectSource(project, file, fileIndex)) action(file, entry)
                true
            }, scope)
        }

        fun drainQueue() {
            while (queue.isNotEmpty()) {
                ProgressManager.checkCanceled()
                processSourceEntries(queue.removeFirst(), ::visitEntry)
            }
        }

        enqueue(HonoRouteIndex.DIRECT_KEY)
        drainQueue()

        if (defaultExportFiles.isEmpty()) return offsetsByFile
        val aliasEntries = hashMapOf<VirtualFile, HonoIndexEntry>()
        processSourceEntries(HonoRouteIndex.ALIAS_DEFAULT_KEY) { file, entry -> aliasEntries[file] = entry }
        if (aliasEntries.isNotEmpty()) {
            AliasDefaultLookup(project, psiManager, fileIndex, aliasEntries, ::visitEntry)
                .resolveAll(defaultExportFiles, ::drainQueue)
        }
        return offsetsByFile
    }

    private fun longestAliasWord(alias: String): String? =
        ALIAS_WORD.findAll(alias).maxByOrNull { it.value.length }?.value

    private fun collectExactAliasWordsByStem(
        project: Project,
        psiManager: PsiManager,
        fileIndex: ProjectFileIndex,
        aliasFiles: Collection<VirtualFile>,
    ): Map<String, Set<String>> {
        val wordsByStem = hashMapOf<String, MutableSet<String>>()
        val tsConfigs = linkedSetOf<TypeScriptConfig>()
        val packageJsons = linkedSetOf<VirtualFile>()
        val manifestCache = hashMapOf<VirtualFile, VirtualFile?>()
        for (file in aliasFiles) {
            ProgressManager.checkCanceled()
            TypeScriptConfigUtil.getConfigForFile(project, file)?.let(tsConfigs::add)
            nearestPackageJson(file.parent, fileIndex, manifestCache)?.let(packageJsons::add)
        }
        for (config in tsConfigs) {
            ProgressManager.checkCanceled()
            for (substitution in config.pathMappings.substitutions) {
                if (!substitution.isExact) continue
                val word = longestAliasWord(substitution.mappedName) ?: continue
                for (mapping in substitution.mappings) {
                    wordsByStem.getOrPut(HonoRouteIndex.moduleStem(mapping.mapping), ::linkedSetOf).add(word)
                }
            }
        }
        for (manifest in packageJsons) {
            ProgressManager.checkCanceled()
            val text = psiManager.findFile(manifest)?.text ?: continue
            val imports = parsePackageImports(text) ?: continue
            for ((alias, targetElement) in imports.entrySet()) {
                if (!alias.startsWith("#") || "*" in alias) continue
                val word = longestAliasWord(alias) ?: continue
                for (target in collectRelativeImportTargets(targetElement)) {
                    wordsByStem.getOrPut(HonoRouteIndex.moduleStem(target), ::linkedSetOf).add(word)
                }
            }
        }
        return wordsByStem
    }

    private fun nearestPackageJson(
        start: VirtualFile?,
        fileIndex: ProjectFileIndex,
        cache: MutableMap<VirtualFile, VirtualFile?>,
    ): VirtualFile? {
        val visited = mutableListOf<VirtualFile>()
        var current = start
        var found: VirtualFile? = null
        while (current != null && fileIndex.isInContent(current)) {
            if (cache.containsKey(current)) {
                found = cache[current]
                break
            }
            visited += current
            val manifest = current.findChild("package.json")
            if (manifest != null && !manifest.isDirectory) {
                found = manifest
                break
            }
            current = current.parent
        }
        for (dir in visited) cache[dir] = found
        return found
    }

    private fun parsePackageImports(text: String): JsonObject? = try {
        (JsonParser.parseString(text) as? JsonObject)?.get("imports") as? JsonObject
    } catch (_: JsonParseException) {
        null
    }

    private fun collectRelativeImportTargets(root: JsonElement): List<String> {
        val targets = mutableListOf<String>()
        val stack = ArrayDeque<JsonElement>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            when (val current = stack.removeLast()) {
                is JsonPrimitive -> if (current.isString) {
                    val value = current.asString
                    if (value.startsWith("./") || value.startsWith("../")) targets += value
                }
                is JsonArray -> for (item in current) stack.addLast(item)
                is JsonObject -> for ((_, value) in current.entrySet()) stack.addLast(value)
            }
        }
        return targets
    }

    private class AliasDefaultLookup(
        private val project: Project,
        private val psiManager: PsiManager,
        private val fileIndex: ProjectFileIndex,
        private val entries: Map<VirtualFile, HonoIndexEntry>,
        private val visit: (VirtualFile, HonoIndexEntry) -> Unit,
    ) {
        private val remaining = entries.keys.toMutableSet()
        private val searchedDefaults = hashSetOf<VirtualFile>()
        private val indexCandidateFiles by lazy(LazyThreadSafetyMode.NONE) {
            findCandidateFiles(entries.keys, listOf("index"), caseSensitively = false)
        }
        private val exactAliasWordsByStem by lazy(LazyThreadSafetyMode.NONE) {
            collectExactAliasWordsByStem(project, psiManager, fileIndex, entries.keys)
        }

        fun resolveAll(defaultExportFiles: Set<VirtualFile>, drainQueue: () -> Unit) {
            while (remaining.isNotEmpty()) {
                val nextDefaults = defaultExportFiles.filter { it !in searchedDefaults }
                if (nextDefaults.isEmpty()) break
                for (defaultFile in nextDefaults) {
                    ProgressManager.checkCanceled()
                    if (remaining.isEmpty()) break
                    searchedDefaults += defaultFile
                    searchDefaultFile(defaultFile)
                }
                drainQueue()
            }
        }

        private fun searchDefaultFile(defaultFile: VirtualFile) {
            val defaultPsi = psiManager.findFile(defaultFile) ?: return
            if (defaultFile.nameWithoutExtension.equals("index", ignoreCase = true)) {
                defaultPsi.containingDirectory?.let { searchReferrers(it, remaining) }
                if (remaining.isEmpty()) return
                val explicitIndexCandidates = remaining.filterTo(hashSetOf()) { it in indexCandidateFiles }
                if (explicitIndexCandidates.isNotEmpty()) searchReferrers(defaultPsi, explicitIndexCandidates)
            } else {
                searchReferrers(defaultPsi, remaining)
            }
            if (remaining.isEmpty()) return
            searchConfiguredAliases(defaultFile)
        }

        private fun searchReferrers(target: PsiElement, candidates: Collection<VirtualFile>) {
            val scope = GlobalSearchScope.filesScope(project, candidates)
            // Search callbacks may run off the calling thread.
            val matched = ConcurrentHashMap.newKeySet<VirtualFile>()
            ReferencesSearch.search(target, scope).forEach(Processor { reference ->
                ProgressManager.checkCanceled()
                reference.element.containingFile?.virtualFile?.let(matched::add)
                true
            })
            consumeMatches(matched)
        }

        private fun searchConfiguredAliases(defaultFile: VirtualFile) {
            val words = HonoRouteIndex.fileStems(defaultFile)
                .flatMapTo(linkedSetOf()) { exactAliasWordsByStem[it].orEmpty() }
            if (words.isEmpty()) return
            consumeMatches(findCandidateFiles(remaining, words, caseSensitively = true))
        }

        private fun findCandidateFiles(
            files: Collection<VirtualFile>,
            words: Collection<String>,
            caseSensitively: Boolean,
        ): Set<VirtualFile> {
            val searchHelper = PsiSearchHelper.getInstance(project)
            val scope = GlobalSearchScope.filesScope(project, files)
            // Search callbacks may run off the calling thread.
            val matched = ConcurrentHashMap.newKeySet<VirtualFile>()
            for (word in words) {
                ProgressManager.checkCanceled()
                searchHelper.processCandidateFilesForText(scope, UsageSearchContext.IN_STRINGS, caseSensitively, word) { file ->
                    ProgressManager.checkCanceled()
                    matched.add(file)
                    true
                }
            }
            return matched
        }

        private fun consumeMatches(matched: Collection<VirtualFile>) {
            for (file in matched) {
                if (remaining.remove(file)) entries[file]?.let { visit(file, it) }
            }
        }
    }
}
