package io.github.darleywey.honoendpoints.analysis

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.lang.typescript.tsconfig.TypeScriptConfig
import com.intellij.lang.typescript.tsconfig.TypeScriptConfigService
import com.intellij.lang.typescript.tsconfig.TypeScriptConfigUtil
import com.intellij.lang.typescript.tsconfig.TypeScriptExtendedConfig
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.InvalidVirtualFileAccessException
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.ProjectScope
import com.intellij.psi.util.CachedValue
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import io.github.darleywey.honoendpoints.project.HonoProjectModel
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/** Safe, bounded package/manifest/`tsconfig` resolution helpers for `.d.ts` source lookup. */
internal object HonoPackageResolver {
    const val MAX_JSON_BYTES = 1L * 1024L * 1024L
    const val MAX_SOURCE_MAP_BYTES = 10L * 1024L * 1024L
    private const val MAX_UPWARD_STEPS = 32
    private val PACKAGE_MANIFEST_KEYS = listOf("name", "exports", "types", "typings", "main", "module")
    private val MAIN_ENTRY_FIELDS = listOf("types", "typings", "source", "module", "main")
    private val EXPORT_CONDITIONS = listOf("types", "source", "development", "import", "default", "require")
    private val EXPORT_SOURCE_CONDITIONS = listOf("source", "development", "import", "default")
    private val TS_EXTENSIONS = listOf(".ts", ".tsx", ".mts", ".cts")
    private val JS_EXTENSIONS = listOf(".js", ".mjs", ".cjs")
    private val SOURCE_EXTENSIONS_ORDER = listOf(".ts", ".tsx", ".mts", ".cts", ".js", ".jsx", ".mjs", ".cjs")
    private val CONVENTIONAL_OUT_DIRS = listOf("dist/", "build/", "types/", "lib/")
    private val BUILD_DIR_NAMES = setOf("dist", "build", "out", "lib")
    private val ENTRY_INDEX_STEMS = setOf("index", "dist/index", "build/index", "types/index", "lib/index")
    private val PACKAGE_CACHE_KEY =
        Key.create<CachedValue<ConcurrentHashMap<String, Optional<VirtualFile>>>>("hono.dts.packageRoot")
    private val WORKSPACE_PACKAGES_KEY =
        Key.create<CachedValue<Map<String, Optional<VirtualFile>>>>("hono.dts.workspacePackages")

    fun isTypeScriptFileName(name: String): Boolean = TS_EXTENSIONS.any(name::endsWith)

    /** Returns the canonical target when [rawVf] is a symlink inside `node_modules` pointing outside it. */
    private fun unwrapSymlinkedNodeModulesFile(rawVf: VirtualFile): VirtualFile {
        if ("/node_modules/" !in rawVf.path) return rawVf
        val canonical = rawVf.canonicalFile ?: return rawVf
        return if ("/node_modules/" !in canonical.path) canonical else rawVf
    }

    fun isContentWorkspaceFile(file: VirtualFile, fileIndex: ProjectFileIndex): Boolean =
        file.isValid && "/node_modules/" !in file.path && fileIndex.isInContent(file) && !fileIndex.isExcluded(file)

    fun isBackendSourceFile(
        project: Project,
        file: VirtualFile,
        fileIndex: ProjectFileIndex = ProjectRootManager.getInstance(project).fileIndex,
    ): Boolean = file.isValid && !HonoSymbols.isDeclarationFileName(file.name) &&
        HonoProjectScanner.isProjectSource(project, file, fileIndex)

    fun parseJsonObject(text: String?): JsonObject? {
        if (text == null) return null
        return try {
            JsonParser.parseString(text) as? JsonObject
        } catch (_: JsonParseException) {
            null
        }
    }

    fun JsonObject.stringField(name: String): String? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.asString

    fun readBoundedText(file: VirtualFile, maxBytes: Long): String? {
        if (!file.isValid || file.isDirectory || file.`is`(VFileProperty.SPECIAL)) return null
        try {
            FileDocumentManager.getInstance().getCachedDocument(file)?.let { doc ->
                return if (doc.textLength.toLong() <= maxBytes) doc.text else null
            }
            if (file.length > maxBytes) return null
            val bytes = file.inputStream.use { input ->
                val buffer = ByteArray(8192)
                val out = ByteArrayOutputStream()
                var total = 0L
                while (true) {
                    ProgressManager.checkCanceled()
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) return null
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            return String(bytes, file.charset).removePrefix("\uFEFF")
        } catch (_: IOException) {
            return null
        } catch (_: InvalidVirtualFileAccessException) {
            return null
        }
    }

    /**
     * Resolves a relative path from [base] strictly within [boundary] (including after resolving symlinks).
     * Never delegates to `VfsUtilCore.findRelativeFile`, blocking URI schemes, drive letters, UNC paths, and `!/`.
     */
    fun resolveRelativeWithin(
        base: VirtualFile,
        boundary: VirtualFile,
        rawPath: String,
        allowBackslash: Boolean = false,
    ): VirtualFile? {
        if (!base.isValid || !base.isDirectory || !boundary.isValid || !boundary.isDirectory) return null
        if (rawPath.isEmpty() || '\u0000' in rawPath || ':' in rawPath || "!/" in rawPath) return null
        if (!allowBackslash && '\\' in rawPath) return null
        val normalized = if (allowBackslash) rawPath.replace('\\', '/') else rawPath
        if (normalized.startsWith("/")) return null
        if (!VfsUtilCore.isAncestor(boundary, base, false)) return null

        var current: VirtualFile = base
        for (segment in normalized.split('/')) {
            ProgressManager.checkCanceled()
            when (segment) {
                "", "." -> continue
                ".." -> {
                    val parent = current.parent ?: return null
                    if (!VfsUtilCore.isAncestor(boundary, parent, false)) return null
                    current = parent
                }
                else -> {
                    current = current.findChild(segment)?.takeIf { it.isValid } ?: return null
                }
            }
        }
        val canonicalBoundary = boundary.canonicalPath?.let(FileUtil::toSystemIndependentName) ?: return null
        val canonicalTarget = current.canonicalPath?.let(FileUtil::toSystemIndependentName) ?: return null
        if (!FileUtil.isAncestor(canonicalBoundary, canonicalTarget, false)) return null
        return current
    }

    fun stripSingleJsExtension(name: String): Pair<String, String?> = when {
        name.endsWith(".mjs") -> name.dropLast(4) to ".mjs"
        name.endsWith(".cjs") -> name.dropLast(4) to ".cjs"
        name.endsWith(".js") -> name.dropLast(3) to ".js"
        else -> name to null
    }

    fun declarationSuffixForJsExtension(ext: String?): String? = when (ext) {
        ".mjs" -> ".d.mts"
        ".cjs" -> ".d.cts"
        ".js" -> ".d.ts"
        else -> null
    }

    fun declarationCandidates(name: String, includeDeclarations: Boolean, preferDeclarations: Boolean = false): List<String> {
        if (HonoSymbols.isDeclarationFileName(name)) return listOf(name)
        val (stem, jsExt) = stripSingleJsExtension(name)
        val preferDts = includeDeclarations && preferDeclarations
        val matchingDts = if (includeDeclarations) declarationSuffixForJsExtension(jsExt) else null
        return buildList {
            if (preferDts && matchingDts != null) add("$stem$matchingDts")
            TS_EXTENSIONS.forEach { add("$stem$it") }
            if (includeDeclarations) {
                if (!preferDts && matchingDts != null) add("$stem$matchingDts")
                HonoSymbols.DECLARATION_SUFFIXES.forEach { add("$stem$it") }
            }
            if (preferDts && jsExt != null) add(name)
            JS_EXTENSIONS.forEach { add("$stem$it") }
        }.distinct()
    }

    private fun readPackageManifest(dir: VirtualFile): JsonObject? {
        val candidate = dir.findChild("package.json")?.takeIf { it.isValid && !it.isDirectory } ?: return null
        return parseJsonObject(readBoundedText(candidate, MAX_JSON_BYTES))
    }

    fun enclosingPackage(startDir: VirtualFile?, maxSteps: Int = MAX_UPWARD_STEPS): Pair<VirtualFile, JsonObject>? {
        var dir = startDir
        var steps = 0
        while (dir != null && dir.isValid && dir.name != "node_modules" && steps < maxSteps) {
            ProgressManager.checkCanceled()
            val json = readPackageManifest(dir)
            if (json != null && PACKAGE_MANIFEST_KEYS.any(json::has)) {
                return dir to json
            }
            dir = dir.parent
            steps++
        }
        return null
    }

    fun findWorkspacePackageRoot(project: Project, rawVf: VirtualFile): VirtualFile? {
        val startDir = unwrapSymlinkedNodeModulesFile(rawVf).parent ?: return null
        val (pkgDir, manifest) = enclosingPackage(startDir) ?: return null
        val cache = HonoProjectModel.cachedMetadataMap(project, PACKAGE_CACHE_KEY)
        cache[pkgDir.url]?.let { cached ->
            val target = cached.orElse(null)
            if (target == null || target.isValid) return target
        }
        val found = resolveWorkspacePackageRoot(project, pkgDir, manifest)
        cache[pkgDir.url] = Optional.ofNullable(found)
        return found
    }

    private fun resolveWorkspacePackageRoot(project: Project, pkgDir: VirtualFile, manifest: JsonObject): VirtualFile? {
        val fileIndex = ProjectRootManager.getInstance(project).fileIndex
        val pkgName = manifest.stringField("name")?.takeIf { it.isNotBlank() }
        val inContentDir = pkgDir.takeIf { isContentWorkspaceFile(it, fileIndex) }
            ?: pkgDir.canonicalFile?.takeIf { isContentWorkspaceFile(it, fileIndex) }
        if (inContentDir != null) {
            return normalizeWorkspacePackageDir(inContentDir, pkgName, fileIndex)
        }
        if (pkgName == null) return null
        return workspacePackagesByName(project)[pkgName]?.orElse(null)?.takeIf { it.isValid }
    }

    private fun normalizeWorkspacePackageDir(dir: VirtualFile, pkgName: String?, fileIndex: ProjectFileIndex): VirtualFile {
        // If `dist/` is not excluded and contains a published copy of `package.json`, prefer the enclosing package root.
        if (dir.name in BUILD_DIR_NAMES && pkgName != null) {
            val parentPkg = enclosingPackage(dir.parent, maxSteps = 2)
            if (parentPkg != null && parentPkg.second.stringField("name") == pkgName &&
                isContentWorkspaceFile(parentPkg.first, fileIndex)
            ) {
                return parentPkg.first
            }
        }
        return dir
    }

    private fun workspacePackagesByName(project: Project): Map<String, Optional<VirtualFile>> =
        HonoProjectModel.cachedMetadataValue(project, WORKSPACE_PACKAGES_KEY) {
            val fileIndex = ProjectRootManager.getInstance(project).fileIndex
            val seen = hashMapOf<String, Optional<VirtualFile>>()
            for (manifest in FilenameIndex.getVirtualFilesByName("package.json", ProjectScope.getContentScope(project))) {
                ProgressManager.checkCanceled()
                val parent = manifest.parent ?: continue
                if (!isContentWorkspaceFile(parent, fileIndex)) continue
                val name = parseJsonObject(readBoundedText(manifest, MAX_JSON_BYTES))
                    ?.stringField("name")?.takeIf { it.isNotBlank() } ?: continue
                val normalized = normalizeWorkspacePackageDir(parent, name, fileIndex)
                seen.merge(name, Optional.of(normalized)) { existing, incoming ->
                    if (existing.orElse(null) == incoming.orElse(null)) existing else Optional.empty()
                }
            }
            seen
        }

    /** Resolves a bare package specifier (e.g. `@org/api` or `@org/api/types`) via `node_modules` declarations. */
    fun resolveNodeModulesEntry(from: PsiFile, specifier: String?, preferDeclarations: Boolean = true): PsiFile? {
        if (specifier == null || specifier.isEmpty() || specifier.startsWith(".") || specifier.startsWith("/") ||
            specifier.startsWith("#") || ':' in specifier || "!/" in specifier ||
            '\\' in specifier || '\u0000' in specifier || HonoSymbols.isHonoModule(specifier)
        ) {
            return null
        }
        val (pkgSegments, subpath) = splitPackageSpecifier(specifier) ?: return null
        val startDir = from.originalFile.virtualFile?.parent ?: return null
        val psiManager = PsiManager.getInstance(from.project)
        var dir: VirtualFile? = startDir
        var steps = 0
        while (dir != null && dir.isValid && steps < MAX_UPWARD_STEPS) {
            ProgressManager.checkCanceled()
            val nodeModules = dir.findChild("node_modules")?.takeIf { it.isValid && it.isDirectory }
            if (nodeModules != null) {
                var pkgDir: VirtualFile? = nodeModules
                for (segment in pkgSegments) {
                    pkgDir = pkgDir?.findChild(segment)?.takeIf { it.isValid && it.isDirectory }
                }
                if (pkgDir != null) {
                    val entry = resolvePackageEntryFile(pkgDir, subpath, preferDeclarations) ?: return null
                    return psiManager.findFile(entry)
                }
            }
            dir = dir.parent
            steps++
        }
        return null
    }

    private fun splitPackageSpecifier(specifier: String): Pair<List<String>, String?>? {
        val parts = specifier.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        return if (specifier.startsWith("@")) {
            if (parts.size < 2) null
            else parts.take(2) to parts.drop(2).joinToString("/").ifEmpty { null }
        } else {
            listOf(parts[0]) to parts.drop(1).joinToString("/").ifEmpty { null }
        }
    }

    private fun resolvePackageEntryFile(pkgDir: VirtualFile, subpath: String?, preferDeclarations: Boolean): VirtualFile? {
        val manifest = readPackageManifest(pkgDir)
        val exportKey = if (subpath == null) "." else "./$subpath"
        if (manifest != null) {
            val exports = manifest.get("exports")
            if (exports != null) {
                val target = when {
                    exports is JsonObject && exports.keySet().any { it.startsWith(".") } ->
                        resolveExportTarget(exports, exportKey)
                    subpath == null -> pickDeclarationTarget(exports)
                    else -> null
                }
                return target?.let { findEntryVirtualFile(pkgDir, it, preferDeclarations) }
            }
            if (subpath == null) {
                for (field in MAIN_ENTRY_FIELDS) {
                    val value = manifest.stringField(field) ?: continue
                    findEntryVirtualFile(pkgDir, value, preferDeclarations)?.let { return it }
                }
            }
        }
        return findEntryVirtualFile(pkgDir, subpath ?: "index", preferDeclarations)
    }

    private fun resolveExportTarget(exports: JsonObject, key: String): String? {
        // Explicit entries, including null exclusions, win over all patterns.
        if (exports.has(key)) return pickDeclarationTarget(exports.get(key))
        val pattern = exports.keySet().asSequence()
            .filter { it.startsWith("./") && it.count { c -> c == '*' } == 1 }
            .filter { key.length >= it.length && key.startsWith(it.substringBefore('*')) && key.endsWith(it.substringAfter('*')) }
            .maxWithOrNull(compareBy<String> { it.indexOf('*') }.thenBy { it.length }) ?: return null
        val capture = key.substring(pattern.indexOf('*'), key.length - pattern.substringAfter('*').length)
        return pickDeclarationTarget(exports.get(pattern))?.replace("*", capture)
    }

    private fun pickDeclarationTarget(element: JsonElement?): String? = when (element) {
        null, is JsonNull -> null
        is JsonPrimitive -> element.takeIf { it.isString }?.asString
        is JsonArray -> element.firstNotNullOfOrNull(::pickDeclarationTarget)
        is JsonObject -> EXPORT_CONDITIONS.firstNotNullOfOrNull { pickDeclarationTarget(element.get(it)) }
        else -> null
    }

    private fun firstMatchingFile(dir: VirtualFile, boundary: VirtualFile, candidates: List<String>): VirtualFile? =
        candidates.firstNotNullOfOrNull { candidate ->
            resolveRelativeWithin(dir, boundary, candidate)?.takeIf { !it.isDirectory }
        }

    private fun findEntryVirtualFile(pkgDir: VirtualFile, relative: String, preferDeclarations: Boolean): VirtualFile? {
        val cleaned = relative.removePrefix("./")
        if (cleaned.isEmpty() || cleaned.startsWith("/")) return null
        val slash = cleaned.lastIndexOf('/')
        val parentDir = if (slash >= 0) {
            resolveRelativeWithin(pkgDir, pkgDir, cleaned.substring(0, slash))?.takeIf { it.isDirectory } ?: return null
        } else {
            pkgDir
        }
        val leafName = if (slash >= 0) cleaned.substring(slash + 1) else cleaned
        if (leafName.isEmpty() || leafName == "." || leafName == "..") return null

        val (_, jsExt) = stripSingleJsExtension(leafName)
        if (preferDeclarations && jsExt != null) {
            val candidates = declarationCandidates(leafName, includeDeclarations = true, preferDeclarations = true)
            firstMatchingFile(parentDir, pkgDir, candidates)?.let { return it }
        } else {
            resolveRelativeWithin(parentDir, pkgDir, leafName)?.takeIf { !it.isDirectory }?.let { return it }
            if (!HonoSymbols.isDeclarationFileName(leafName)) {
                val candidates = declarationCandidates(leafName, includeDeclarations = true, preferDeclarations = preferDeclarations)
                firstMatchingFile(parentDir, pkgDir, candidates)?.let { return it }
            }
        }
        val sub = resolveRelativeWithin(parentDir, pkgDir, leafName)?.takeIf { it.isDirectory } ?: return null
        val indexCandidates = declarationCandidates("index", includeDeclarations = true, preferDeclarations = preferDeclarations)
        return firstMatchingFile(sub, pkgDir, indexCandidates)
    }

    fun relativePathToPackage(rawVf: VirtualFile, packageRoot: VirtualFile): String? {
        VfsUtilCore.getRelativePath(rawVf, packageRoot)?.let { return it }
        val canonicalVf = rawVf.canonicalFile ?: rawVf
        val canonicalRoot = packageRoot.canonicalFile ?: packageRoot
        VfsUtilCore.getRelativePath(canonicalVf, canonicalRoot)?.let { return it }
        val (copyRoot, _) = enclosingPackage(rawVf.parent) ?: return null
        return VfsUtilCore.getRelativePath(rawVf, copyRoot)
    }

    fun findMappedSourceFiles(
        project: Project,
        packageRoot: VirtualFile,
        rawVf: VirtualFile,
        relFromPackage: String? = relativePathToPackage(rawVf, packageRoot),
    ): List<VirtualFile> {
        val stem = stripDeclarationSuffix(rawVf.name) ?: return emptyList()
        val fileIndex = ProjectRootManager.getInstance(project).fileIndex
        val candidates = linkedSetOf<VirtualFile>()

        fun addStem(dir: VirtualFile?, relativeStem: String) {
            if (dir == null || !dir.isDirectory) return
            val normalized = relativeStem.removePrefix("./")
            if (normalized.startsWith("/")) return
            for (ext in SOURCE_EXTENSIONS_ORDER) {
                val vf = resolveRelativeWithin(dir, packageRoot, "$normalized$ext")?.takeIf { !it.isDirectory } ?: continue
                if (isBackendSourceFile(project, vf, fileIndex)) candidates += vf
            }
        }

        if (relFromPackage != null) {
            collectManifestSourceFiles(project, packageRoot, relFromPackage, fileIndex, candidates)
        }
        collectTsConfigSources(project, packageRoot, rawVf, relFromPackage, ::addStem)

        if (relFromPackage != null) {
            for (prefix in CONVENTIONAL_OUT_DIRS) {
                if (relFromPackage.startsWith(prefix)) {
                    val relStem = stripDeclarationSuffix(relFromPackage.removePrefix(prefix)) ?: continue
                    addStem(packageRoot.findChild("src"), relStem)
                    addStem(packageRoot, relStem)
                }
            }
            if ('/' !in relFromPackage) {
                addStem(packageRoot.findChild("src"), stem)
                addStem(packageRoot, stem)
            }
        }
        return candidates.toList()
    }

    private fun collectManifestSourceFiles(
        project: Project,
        packageRoot: VirtualFile,
        relFromPackage: String,
        fileIndex: ProjectFileIndex,
        out: MutableSet<VirtualFile>,
    ) {
        val manifest = readPackageManifest(packageRoot) ?: return
        fun addTarget(target: String) {
            val vf = resolveRelativeWithin(packageRoot, packageRoot, target.removePrefix("./"), allowBackslash = true)
                ?.takeIf { !it.isDirectory }
            if (vf != null && isBackendSourceFile(project, vf, fileIndex)) out += vf
        }

        val normalizedRel = "./$relFromPackage"
        manifest.get("exports")?.let { exports ->
            collectExportSourceTargets(exports, normalizedRel).forEach(::addTarget)
        }
        val typesField = (manifest.stringField("types") ?: manifest.stringField("typings"))?.let(::normalizeDotRelative)
        val sourceField = manifest.stringField("source") ?: return
        val relStem = stripDeclarationSuffix(relFromPackage)
        if (typesField == normalizedRel || (typesField == null && relStem in ENTRY_INDEX_STEMS)) {
            addTarget(sourceField)
        }
    }

    private fun collectTsConfigSources(
        project: Project,
        packageRoot: VirtualFile,
        rawVf: VirtualFile,
        relFromPackage: String?,
        addStem: (VirtualFile?, String) -> Unit,
    ) {
        val seenConfigs = hashSetOf<VirtualFile>()
        val seenSourceFiles = hashSetOf<VirtualFile>()

        fun processConfig(tsConfig: TypeScriptConfig) {
            val cfgVf = tsConfig.configFile
            if (!cfgVf.isValid || !seenConfigs.add(cfgVf)) return
            val cfgDir = cfgVf.parent?.let { canonicalContainedDir(it, packageRoot) } ?: return
            // Read raw compiler options so we validate containment before any VFS lookup and avoid
            // `effectiveOutDirectory` / `effectiveDeclarationDirectory` falling back to `packageRoot`.
            val outDirs = listOfNotNull(
                resolveConfigOptionDir(tsConfig, cfgDir, packageRoot, "declarationDir"),
                resolveConfigOptionDir(tsConfig, cfgDir, packageRoot, "outDir"),
            ).distinct()
            if (outDirs.isEmpty()) return
            val rootDirs = listOfNotNull(
                resolveConfigOptionDir(tsConfig, cfgDir, packageRoot, "rootDir"),
                cfgDir.findChild("src")?.let { canonicalContainedDir(it, packageRoot) },
                cfgDir,
            ).distinct()
            matchOutToRoot(rawVf, packageRoot, relFromPackage, outDirs, rootDirs, addStem)
        }

        for (router in HonoProjectModel.routeGraph(project).routersIn(packageRoot)) {
            ProgressManager.checkCanceled()
            val srcVf = router.constructor.containingFile?.originalFile?.virtualFile ?: continue
            if (!seenSourceFiles.add(srcVf)) continue
            TypeScriptConfigUtil.getConfigForFile(project, srcVf)?.let(::processConfig)
        }

        val configFiles = packageRoot.children.filter {
            it.isValid && !it.isDirectory && it.name.startsWith("tsconfig") && it.name.endsWith(".json")
        }.sortedBy { if (it.name == "tsconfig.json") "" else it.name }
        for (cfgVf in configFiles) {
            ProgressManager.checkCanceled()
            if (cfgVf in seenConfigs) continue
            if (cfgVf.length !in 0..MAX_JSON_BYTES) continue
            TypeScriptConfigService.Provider.parseConfigFile(project, cfgVf)?.let(::processConfig)
        }
    }

    private fun resolveConfigOptionDir(
        tsConfig: TypeScriptConfig,
        cfgDir: VirtualFile,
        packageRoot: VirtualFile,
        option: String,
    ): VirtualFile? {
        val owner = (tsConfig as? TypeScriptExtendedConfig)?.getEffectiveConfig { it.hasCompilerOption(option) }
            ?: tsConfig
        val rawDir = owner.getRawCompilerOption(option)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val usesConfigDir = rawDir == "\${configDir}" ||
            rawDir.startsWith("\${configDir}/") ||
            rawDir.startsWith("\${configDir}\\")
        val baseDir = if (usesConfigDir) {
            cfgDir
        } else {
            owner.configFile.parent?.let { canonicalContainedDir(it, packageRoot) }
        }
        return resolveConfigDir(baseDir, packageRoot, rawDir, usesConfigDir)
    }

    private fun resolveConfigDir(
        baseDir: VirtualFile?,
        packageRoot: VirtualFile,
        trimmed: String,
        usesConfigDir: Boolean,
    ): VirtualFile? {
        val expanded = if (usesConfigDir) {
            val suffix = trimmed.removePrefix("\${configDir}").removePrefix("/").removePrefix("\\")
            if (suffix.isEmpty()) return baseDir?.let { canonicalContainedDir(it, packageRoot) }
            suffix
        } else {
            trimmed
        }
        if ('\u0000' in expanded || "!/" in expanded) return null
        val normalized = expanded.replace('\\', '/')
        if (normalized.startsWith("//")) return null
        if (normalized.startsWith("/") || FileUtil.isAbsolute(normalized)) {
            val canonicalPath = FileUtil.toCanonicalPath(normalized)
            val packagePath = FileUtil.toSystemIndependentName(packageRoot.path)
            val canonicalPkgPath = packageRoot.canonicalPath?.let(FileUtil::toSystemIndependentName)
            val insidePackage = FileUtil.isAncestor(packagePath, canonicalPath, false) ||
                (canonicalPkgPath != null && FileUtil.isAncestor(canonicalPkgPath, canonicalPath, false))
            if (!insidePackage) return null
            val direct = packageRoot.fileSystem.findFileByPath(canonicalPath) ?: return null
            return canonicalContainedDir(direct, packageRoot)
        }
        val base = baseDir ?: return null
        return resolveRelativeWithin(base, packageRoot, expanded, allowBackslash = true)?.takeIf { it.isDirectory }
    }

    private fun canonicalContainedDir(dir: VirtualFile, packageRoot: VirtualFile): VirtualFile? {
        if (!dir.isValid || !dir.isDirectory) return null
        val canonicalPkg = packageRoot.canonicalPath?.let(FileUtil::toSystemIndependentName) ?: return null
        val canonicalDir = dir.canonicalPath?.let(FileUtil::toSystemIndependentName) ?: return null
        return if (FileUtil.isAncestor(canonicalPkg, canonicalDir, false)) dir else null
    }

    private fun matchOutToRoot(
        rawVf: VirtualFile,
        packageRoot: VirtualFile,
        relFromPackage: String?,
        outDirs: Collection<VirtualFile>,
        rootDirs: List<VirtualFile>,
        addStem: (VirtualFile?, String) -> Unit,
    ) {
        val canonicalVf = rawVf.canonicalFile ?: rawVf
        for (outDir in outDirs) {
            val rel = VfsUtilCore.getRelativePath(rawVf, outDir)
                ?: VfsUtilCore.getRelativePath(canonicalVf, outDir.canonicalFile ?: outDir)
                ?: run {
                    val outRel = VfsUtilCore.getRelativePath(outDir, packageRoot) ?: return@run null
                    when {
                        relFromPackage == null -> null
                        outRel.isEmpty() -> relFromPackage
                        relFromPackage.startsWith("$outRel/") -> relFromPackage.removePrefix("$outRel/")
                        else -> null
                    }
                } ?: continue
            val relStem = stripDeclarationSuffix(rel) ?: continue
            for (rootDir in rootDirs) addStem(rootDir, relStem)
        }
    }

    private fun stripDeclarationSuffix(name: String): String? {
        for (suffix in HonoSymbols.DECLARATION_SUFFIXES) {
            if (name.endsWith(suffix, ignoreCase = true)) return name.dropLast(suffix.length)
        }
        return null
    }

    private fun normalizeDotRelative(path: String): String {
        val normalized = path.replace('\\', '/')
        return if (normalized.startsWith("./") || normalized.startsWith("../")) normalized else "./$normalized"
    }

    private fun collectExportSourceTargets(element: JsonElement, normalizedTypesPath: String): List<String> {
        val targets = mutableListOf<String>()
        val stack = ArrayDeque<JsonElement>()
        stack.addLast(element)
        while (stack.isNotEmpty()) {
            ProgressManager.checkCanceled()
            when (val current = stack.removeLast()) {
                is JsonObject -> {
                    val directTypes = current.get("types")?.let(::findStrings).orEmpty()
                    val nestedTypes = listOf("import", "require").flatMap { key ->
                        (current.get(key) as? JsonObject)?.get("types")?.let(::findStrings).orEmpty()
                    }
                    val allTypes = (directTypes + nestedTypes).map(::normalizeDotRelative)
                    if (normalizedTypesPath in allTypes) {
                        for (key in EXPORT_SOURCE_CONDITIONS) {
                            current.get(key)?.let(::findStrings).orEmpty()
                                .filter(::isTypeScriptFileName)
                                .forEach(targets::add)
                        }
                    }
                    for ((_, value) in current.entrySet()) stack.addLast(value)
                }
                is JsonArray -> for (item in current) stack.addLast(item)
                else -> Unit
            }
        }
        return targets
    }

    private fun findStrings(element: JsonElement): List<String> = when (element) {
        is JsonPrimitive -> if (element.isString) listOf(element.asString) else emptyList()
        is JsonArray -> element.flatMap(::findStrings)
        is JsonObject -> element.entrySet().flatMap { findStrings(it.value) }
        else -> emptyList()
    }
}
