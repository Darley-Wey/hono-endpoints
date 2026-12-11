package io.github.darleywey.honoendpoints.analysis

import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.ProjectScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.util.PsiTreeUtil
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import io.github.darleywey.honoendpoints.model.HonoEndpoint
import io.github.darleywey.honoendpoints.model.HonoEndpointGroup
import io.github.darleywey.honoendpoints.model.HonoMount
import io.github.darleywey.honoendpoints.model.HonoMountIndex
import io.github.darleywey.honoendpoints.model.HonoRouteGraph
import java.util.concurrent.ConcurrentHashMap

/**
 * Discovers Hono routes through PSI references and composes mounted child paths.
 */
object HonoProjectScanner {
    fun scanProject(project: Project): List<HonoEndpointGroup> = scanGraph(project).groups

    internal fun scanGraph(project: Project): HonoRouteGraph {
        if (project.isDisposed || DumbService.isDumb(project)) return HonoRouteGraph()
        val resolver = HonoRouterResolver()
        val builder = HonoRouteGraphBuilder(resolver)
        for (file in candidateFiles(project)) {
            ProgressManager.checkCanceled()
            builder.collect(file)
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

    /** The editor needs mount sites even before anyone opens the Endpoints window. */
    internal fun scanMounts(project: Project): HonoMountIndex {
        val candidates = ConcurrentHashMap.newKeySet<VirtualFile>()
        PsiSearchHelper.getInstance(project).processCandidateFilesForText(
            ProjectScope.getContentScope(project), UsageSearchContext.IN_CODE, true, "route",
        ) { file ->
            if (isProjectSource(project, file)) candidates.add(file)
            true
        }
        val resolver = HonoRouterResolver()
        val manager = PsiManager.getInstance(project)
        val mounts = mutableListOf<HonoMount>()
        for (candidate in candidates.sortedBy { it.path }) {
            ProgressManager.checkCanceled()
            val file = manager.findFile(candidate) ?: continue
            PsiTreeUtil.processElements(file) { element ->
                if (element is JSCallExpression) {
                    ProgressManager.checkCanceled()
                    resolver.mount(element)?.let(mounts::add)
                }
                true
            }
        }
        return HonoMountIndex(mounts)
    }

    internal fun isProjectSource(project: Project, file: VirtualFile): Boolean {
        if (file.extension !in HonoSymbols.SOURCE_EXTENSIONS || "/node_modules/" in file.path) return false
        val index = ProjectRootManager.getInstance(project).fileIndex
        return index.isInContent(file) && !index.isExcluded(file)
    }

    private fun candidateFiles(project: Project): List<PsiFile> {
        val psiManager = PsiManager.getInstance(project)
        val scope = ProjectScope.getContentScope(project)
        val files = linkedSetOf<PsiFile>()
        for (extension in HonoSymbols.SOURCE_EXTENSIONS) {
            for (file in FilenameIndex.getAllFilesByExt(project, extension, scope)) {
                ProgressManager.checkCanceled()
                if (!isProjectSource(project, file)) continue
                files += psiManager.findFile(file) ?: continue
            }
        }
        return files.toList()
    }
}
