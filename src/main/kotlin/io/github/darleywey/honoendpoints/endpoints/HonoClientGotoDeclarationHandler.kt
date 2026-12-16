package io.github.darleywey.honoendpoints.endpoints

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.lang.javascript.JavascriptLanguage
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbService
import com.intellij.psi.PsiElement
import io.github.darleywey.honoendpoints.analysis.HonoClientLeafAccess
import io.github.darleywey.honoendpoints.analysis.HonoClientResolver
import io.github.darleywey.honoendpoints.framework.HonoFrameworkDetector
import io.github.darleywey.honoendpoints.framework.HonoSymbols
import io.github.darleywey.honoendpoints.project.HonoProjectModel

/** Navigates from `hc`, `testClient`, and typed `AppClient` proxy accesses to Hono route literals. */
class HonoClientGotoDeclarationHandler : GotoDeclarationHandler {
    override fun getGotoDeclarationTargets(
        sourceElement: PsiElement?,
        offset: Int,
        editor: Editor?,
    ): Array<PsiElement>? {
        val leaf = sourceElement ?: return null
        if (!leaf.isValid || !leaf.language.isKindOf(JavascriptLanguage) || !HonoClientLeafAccess.isCandidateLeaf(leaf)) {
            return null
        }
        val parsed = HonoClientLeafAccess.parse(leaf) ?: return null
        val isTerminal = HonoSymbols.isRpcTerminalMember(parsed.key)
        if (!isTerminal && parsed is HonoClientLeafAccess.Destructuring) return null
        val project = leaf.project
        if (project.isDisposed || DumbService.isDumb(project) || !HonoFrameworkDetector.isPresent(project)) {
            return null
        }
        val resolver = HonoClientResolver(project)
        val terminal = if (isTerminal) resolver.terminalAccess(parsed) else null
        val segment = if (!isTerminal) resolver.segmentAccess(parsed) else null
        if (terminal == null && segment == null) return null

        // Build/fetch the project route graph only after confirming the leaf belongs to a Hono client.
        val graph = HonoProjectModel.routeGraph(project)
        val matches = if (terminal != null) {
            resolver.resolveRoutes(terminal.target, terminal.segments, terminal.httpMethod, graph)
        } else {
            val (view, method) = segment!!
            resolver.resolveRoutes(view.target, view.segments, method, graph)
        }
        val targets = matches.map { it.route.target }.filter { it.isValid }.distinct()
        return targets.takeIf { it.isNotEmpty() }?.toTypedArray()
    }
}
