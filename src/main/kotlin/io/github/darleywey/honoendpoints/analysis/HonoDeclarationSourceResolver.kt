package io.github.darleywey.honoendpoints.analysis

import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeAlias
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.search.GlobalSearchScopesCore
import com.intellij.psi.search.ProjectScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.util.CachedValue
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import io.github.darleywey.honoendpoints.project.HonoProjectModel
import java.util.concurrent.ConcurrentHashMap

/**
 * Orchestrates mapping declarations inside compiled `.d.ts` files back to workspace source files
 * in the same IDE project: Layer 1 via `.d.ts.map` ([HonoDeclarationSourceMap]), Layer 2 via
 * enclosing workspace package (`package.json` / `tsconfig` mapping and package-scoped export search).
 */
internal object HonoDeclarationSourceResolver {
    private data class SourceCacheKey(
        val fileUrl: String,
        val exportedName: String?,
        val allowVariable: Boolean,
        val anchorOffset: Int,
    )

    private val SOURCE_CACHE_KEY =
        Key.create<CachedValue<ConcurrentHashMap<SourceCacheKey, List<SmartPsiElementPointer<PsiElement>>>>>("hono.dts.sourceTargets")

    fun isDeclarationFile(file: PsiFile?): Boolean =
        file?.originalFile?.virtualFile?.name?.let(HonoSymbols::isDeclarationFileName) == true

    /**
     * Resolves a declaration in a `.d.ts` file to candidate source PSI elements inside the same project
     * (excluding `node_modules`, declarations, and test files). Layer 1 (`.d.ts.map`) may resolve to a
     * non-exported local declaration directly referenced by the map; Layer 2 resolves exported symbols.
     */
    fun resolveToSourceDeclarations(
        element: PsiElement,
        exportedName: String?,
        allowVariable: Boolean = false,
    ): List<PsiElement> {
        ProgressManager.checkCanceled()
        if (!element.isValid) return emptyList()
        val project = element.project
        if (project.isDisposed || DumbService.isDumb(project)) return emptyList()
        val dtsFile = element.containingFile?.originalFile ?: return emptyList()
        val rawVf = dtsFile.virtualFile ?: return emptyList()
        if (!rawVf.isValid || !HonoSymbols.isDeclarationFileName(rawVf.name)) return emptyList()
        val anchorOffset = (element as? TypeScriptTypeAlias)?.nameIdentifier?.textOffset
            ?: (element as? JSVariable)?.nameIdentifier?.textOffset
            ?: element.textOffset
        val cacheKey = SourceCacheKey(rawVf.url, exportedName, allowVariable, anchorOffset)
        val cache = HonoProjectModel.cachedDeclarationMap(project, SOURCE_CACHE_KEY)
        cache[cacheKey]?.let { pointers ->
            val elements = pointers.mapNotNull { it.element?.takeIf(PsiElement::isValid) }
            if (elements.size == pointers.size) return elements
        }
        val resolved = computeSourceDeclarations(project, dtsFile, rawVf, anchorOffset, exportedName, allowVariable)
        val pointers = SmartPointerManager.getInstance(project)
        cache[cacheKey] = resolved.map { pointers.createSmartPsiElementPointer(it) }
        return resolved
    }

    fun findWorkspacePackageRoot(project: Project, dtsFile: PsiFile?): VirtualFile? {
        if (project.isDisposed || DumbService.isDumb(project)) return null
        val rawVf = dtsFile?.originalFile?.virtualFile ?: return null
        if (!rawVf.isValid) return null
        return HonoPackageResolver.findWorkspacePackageRoot(project, rawVf)
    }

    private fun computeSourceDeclarations(
        project: Project,
        dtsFile: PsiFile,
        rawVf: VirtualFile,
        anchorOffset: Int,
        exportedName: String?,
        allowVariable: Boolean,
    ): List<PsiElement> {
        HonoDeclarationSourceMap.resolveViaSourceMap(project, dtsFile, rawVf, anchorOffset, exportedName, allowVariable)?.let {
            return listOf(it)
        }
        val packageRoot = HonoPackageResolver.findWorkspacePackageRoot(project, rawVf) ?: return emptyList()
        val relFromPackage = HonoPackageResolver.relativePathToPackage(rawVf, packageRoot)
        val mappedFiles = HonoPackageResolver.findMappedSourceFiles(project, packageRoot, rawVf, relFromPackage)
        val kind = if (allowVariable) SymbolKind.TYPE_OR_VARIABLE else SymbolKind.TYPE
        val psiManager = PsiManager.getInstance(project)
        for (sourceVf in mappedFiles) {
            ProgressManager.checkCanceled()
            val sourceFile = psiManager.findFile(sourceVf) ?: continue
            val direct = HonoModuleSymbolResolver.findExportedInFile(sourceFile, exportedName, kind)
            if (direct.isNotEmpty()) return direct
        }
        if (exportedName.isNullOrEmpty()) return emptyList()
        return findExportedInPackage(project, packageRoot, exportedName, kind)
    }

    private fun findExportedInPackage(
        project: Project,
        packageRoot: VirtualFile,
        exportedName: String,
        kind: SymbolKind,
    ): List<PsiElement> {
        val searchScope = GlobalSearchScopesCore.directoryScope(project, packageRoot, true)
            .intersectWith(ProjectScope.getContentScope(project))
        val fileIndex = ProjectRootManager.getInstance(project).fileIndex
        val candidateFiles = ConcurrentHashMap.newKeySet<VirtualFile>()
        PsiSearchHelper.getInstance(project).processCandidateFilesForText(
            searchScope,
            UsageSearchContext.IN_CODE,
            true,
            exportedName,
        ) { file ->
            ProgressManager.checkCanceled()
            if (VfsUtilCore.isAncestor(packageRoot, file, true) && HonoPackageResolver.isBackendSourceFile(project, file, fileIndex)) {
                candidateFiles += file
            }
            true
        }
        if (candidateFiles.isEmpty()) return emptyList()
        val psiManager = PsiManager.getInstance(project)
        val results = mutableListOf<PsiElement>()
        for (file in candidateFiles.sortedBy { it.path }) {
            ProgressManager.checkCanceled()
            val psiFile = psiManager.findFile(file) ?: continue
            results += HonoModuleSymbolResolver.findExportedInFile(psiFile, exportedName, kind)
        }
        return results
    }
}
