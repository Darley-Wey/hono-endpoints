package io.github.darleywey.honoendpoints.project

import com.intellij.lang.Language
import com.intellij.lang.javascript.JavascriptLanguage
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.ModificationTracker
import com.intellij.openapi.util.SimpleModificationTracker
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import io.github.darleywey.honoendpoints.analysis.HonoProjectScanner
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import io.github.darleywey.honoendpoints.model.HonoEndpointGroup
import io.github.darleywey.honoendpoints.model.HonoMountIndex
import io.github.darleywey.honoendpoints.model.HonoRouteGraph
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Predicate

/** Project-level cache; the Endpoints adapter never scans PSI on its own. */
object HonoProjectModel {
    private val ROUTES_KEY = Key.create<CachedValue<HonoRouteGraph>>("hono.routes.graph")
    private val JS_LANGUAGE = Predicate<Language> { it.isKindOf(JavascriptLanguage) }

    /** All returned trackers are lock-free, O(1), EDT-safe, and dumb-mode-safe. */
    fun invalidationTrackers(project: Project): Array<ModificationTracker> = arrayOf(
        PsiModificationTracker.getInstance(project).forLanguages(JS_LANGUAGE),
        project.getService(HonoSourceFileTracker::class.java),
        ProjectRootModificationTracker.getInstance(project),
        VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
        DumbService.getInstance(project).modificationTracker,
    )

    internal fun modificationStamp(project: Project): Long =
        if (project.isDisposed) 0L else invalidationTrackers(project).sumOf { it.modificationCount }

    fun modificationTracker(project: Project): ModificationTracker = ModificationTracker {
        modificationStamp(project)
    }

    fun endpointGroups(project: Project): List<HonoEndpointGroup> = routeGraph(project).groups

    internal fun mounts(project: Project): HonoMountIndex = routeGraph(project).mounts

    internal fun routeGraph(project: Project): HonoRouteGraph {
        if (project.isDisposed || DumbService.isDumb(project)) return HonoRouteGraph()
        return CachedValuesManager.getManager(project).getCachedValue(project, ROUTES_KEY, {
            CachedValueProvider.Result.create(
                HonoProjectScanner.scanGraph(project),
                *invalidationTrackers(project),
            )
        }, false)
    }

    internal fun declarationInvalidationTrackers(project: Project): Array<ModificationTracker> =
        invalidationTrackers(project) + project.getService(HonoDeclarationCacheTracker::class.java)

    /** Trackers for parsed `package.json` and `.map` caches that do not depend on JS/TS source PSI edits. */
    private fun metadataInvalidationTrackers(project: Project): Array<ModificationTracker> = arrayOf(
        project.getService(HonoDeclarationCacheTracker::class.java),
        ProjectRootModificationTracker.getInstance(project),
        VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
        DumbService.getInstance(project).modificationTracker,
    )

    internal fun <V : Any> cachedMap(
        project: Project,
        key: Key<CachedValue<ConcurrentHashMap<String, V>>>,
    ): ConcurrentHashMap<String, V> = CachedValuesManager.getManager(project).getCachedValue(project, key, {
        CachedValueProvider.Result.create(ConcurrentHashMap(), *invalidationTrackers(project))
    }, false)

    internal fun <K : Any, V : Any> cachedDeclarationMap(
        project: Project,
        key: Key<CachedValue<ConcurrentHashMap<K, V>>>,
    ): ConcurrentHashMap<K, V> = CachedValuesManager.getManager(project).getCachedValue(project, key, {
        CachedValueProvider.Result.create(ConcurrentHashMap(), *declarationInvalidationTrackers(project))
    }, false)

    internal fun <K : Any, V : Any> cachedMetadataMap(
        project: Project,
        key: Key<CachedValue<ConcurrentHashMap<K, V>>>,
    ): ConcurrentHashMap<K, V> = CachedValuesManager.getManager(project).getCachedValue(project, key, {
        CachedValueProvider.Result.create(ConcurrentHashMap(), *metadataInvalidationTrackers(project))
    }, false)

    internal fun <V : Any> cachedMetadataValue(
        project: Project,
        key: Key<CachedValue<V>>,
        compute: () -> V,
    ): V = CachedValuesManager.getManager(project).getCachedValue(project, key, {
        CachedValueProvider.Result.create(compute(), *metadataInvalidationTrackers(project))
    }, false)
}

/** Tracks VFS content changes to JS/TS sources and module-resolution configs without touching indexes. */
@Service(Service.Level.PROJECT)
internal class HonoSourceFileTracker(project: Project) : SimpleModificationTracker(), Disposable {
    init {
        project.messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    if (events.any(::isRelevantContentChange)) incModificationCount()
                }
            },
        )
    }

    override fun dispose() = Unit

    private fun isRelevantContentChange(event: VFileEvent): Boolean {
        if (event !is VFileContentChangeEvent) return false
        val file = event.file
        if ("/node_modules/" in file.path) return false
        val name = file.name
        val ext = file.extension?.lowercase(Locale.ROOT)
        if (ext in HonoSymbols.SOURCE_EXTENSIONS) return !HonoProjectScanner.isTestPath(name)
        return isConfigManifestName(name)
    }
}

private fun isSourceMapName(name: String): Boolean = name.endsWith(".map", ignoreCase = true)

private fun isConfigManifestName(name: String): Boolean {
    if (!name.endsWith(".json", ignoreCase = true)) return false
    val lower = name.lowercase(Locale.ROOT)
    return lower == "package.json" || lower.startsWith("tsconfig") || lower.startsWith("jsconfig")
}

private fun isDeclarationConfigOrMapName(name: String): Boolean =
    isSourceMapName(name) || isConfigManifestName(name)

/**
 * Tracks unsaved editor edits and VFS updates to manifests/tsconfig/source maps, plus in-place
 * VFS updates to `node_modules` declarations, without invalidating [HonoProjectModel.routeGraph].
 */
@Service(Service.Level.PROJECT)
internal class HonoDeclarationCacheTracker(project: Project) : SimpleModificationTracker(), Disposable {
    init {
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(
            object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) {
                    val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                    if (isDeclarationConfigOrMapName(file.name)) incModificationCount()
                }
            },
            this,
        )
        project.messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    if (events.any(::isRelevantMetadataChange)) incModificationCount()
                }
            },
        )
    }

    override fun dispose() = Unit

    private fun isRelevantMetadataChange(event: VFileEvent): Boolean {
        if (event !is VFileContentChangeEvent) return false
        val file = event.file
        val name = file.name
        if (isDeclarationConfigOrMapName(name)) return true
        return "/node_modules/" in file.path && HonoSymbols.isDeclarationFileName(name)
    }
}
