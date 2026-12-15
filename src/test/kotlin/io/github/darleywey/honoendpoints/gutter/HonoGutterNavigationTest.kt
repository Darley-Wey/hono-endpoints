package io.github.darleywey.honoendpoints.gutter

import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.codeInsight.daemon.GutterIconNavigationHandler
import com.intellij.codeInsight.daemon.LineMarkerInfo.LineMarkerGutterIconRenderer
import com.intellij.icons.AllIcons
import com.intellij.microservices.endpoints.EndpointsProvider
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.testFramework.DumbModeTestUtils
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.darleywey.honoendpoints.analysis.HonoRouterResolver
import io.github.darleywey.honoendpoints.project.HonoProjectModel
import java.awt.datatransfer.DataFlavor

class HonoGutterNavigationTest : BasePlatformTestCase() {
    fun testSelfMountAndLaterRegistrationsUseTheSameSnapshotsInTheEditorAndEndpoints() {
        val file = myFixture.addFileToProject("self.ts", """
            import { Hono } from 'hono'
            const app = new Hono()
            app.get('/health', handler)
            app.route('/copy', app)
            app.post('/late', handler)
            app.route('/second', app)
            new Hono().put('/unrelated', handler)
        """.trimIndent())
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val graph = HonoProjectModel.routeGraph(project)
        val health = contextAt(file, "get('/health'")
        val paths = setOf("/health", "/copy/health", "/second/health", "/second/copy/health")
        assertEquals(paths, graph.endpoints.filter { it.method == "GET" }.map { it.path }.toSet())
        assertEquals(paths, health.paths.fullPaths.toSet())
        assertEquals(paths, health.urlTargets.keys)
        val parents = health.paths.parents.associate { it.fullPath to it.element.textOffset }
        assertEquals(file.text.indexOf("app ="), parents["/health"])
        assertEquals(file.text.indexOf("'/copy'"), parents["/copy/health"])
        assertEquals(file.text.indexOf("'/second'"), parents["/second/health"])
        assertEquals(file.text.indexOf("'/copy'"), parents["/second/copy/health"])
        val lens = HonoParentCodeVisionProvider().computeForEditor(myFixture.editor, file)
            .single { it.first.substring(file.text) == "'/health'" }.second as ClickableTextCodeVisionEntry
        assertEquals("▾ /.../health", lens.text)
        assertEquals(setOf("/late", "/second/late"), contextAt(file, "post('/late'").paths.fullPaths.toSet())
        assertEquals(setOf("/copy", "/second/copy"), contextAt(file, "route('/copy'").paths.fullPaths.toSet())
    }

    fun testRequestMethodsFollowEachMountSnapshotAndExcludeSiblingPaths() {
        val file = myFixture.addFileToProject("requests.ts", """
            import { Hono } from 'hono'
            const child = new Hono()
            child.post('/', handler)
            child.get('/nested', handler)
            const app = new Hono().route('/early', child)
            child.options('/', handler)
            child.head('/', handler)
            app.route('/late', child)
            new Hono().delete('/early', handler)
        """.trimIndent())
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val router = contextAt(file, "Hono()")
        assertEquals(setOf("POST"), router.urlTargets.getValue("/early").methods)
        assertEquals(setOf("POST", "OPTIONS", "HEAD"), router.urlTargets.getValue("/late").methods)
        assertEquals(setOf("POST"), contextAt(file, "route('/early'").urlTargets.getValue("/early").methods)
        assertEquals(setOf("POST", "OPTIONS", "HEAD"), contextAt(file, "route('/late'").urlTargets.getValue("/late").methods)
    }

    fun testEditorShowsGlobesOnlyOnHonoConstructorAndStaticMethods() {
        val file = myFixture.addFileToProject("routes.mts", """
            import { Hono as App } from 'hono'
            const router = new App()
                .get('/health', handler)
                .post('/items', handler)
            router.get(dynamic, handler)
            new Map().get('/other')
            function shadow(App) { new App().get('/shadow', handler) }
        """.trimIndent())
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val markers = myFixture.findAllGutters().filterIsInstance<LineMarkerGutterIconRenderer<*>>()
            .filter { it.tooltipText in setOf("Hono router actions", "Hono endpoint actions") }
        assertEquals(listOf("App", "get", "post"), markers.sortedBy { it.lineMarkerInfo.startOffset }
            .map { it.lineMarkerInfo.element!!.text })
        for (marker in markers) {
            assertSame(AllIcons.Gutter.Web, marker.icon)
            val leaf = marker.lineMarkerInfo.element!!
            assertNull(leaf.firstChild)
            assertEquals(leaf.textOffset, marker.lineMarkerInfo.startOffset)
            assertNotNull(marker.lineMarkerInfo.navigationHandler)
        }
    }

    fun testMountsSupplyDistinctCopyPathsAndNativeHttpTargets() {
        val child = myFixture.addFileToProject("src/child.ts", """
            import { Hono } from 'hono'
            export const child = new Hono()
                .get('/items/:id', handler)
                .post('/items', handler)
        """.trimIndent())
        val parent = myFixture.addFileToProject("src/main.ts", """
            import { Hono } from 'hono'
            import { child as routes } from './child.js'
            new Hono().basePath('/api')
                .route('/v1', routes)
                .route('/v2', routes)
            new Hono().get('/unrelated', handler)
        """.trimIndent())
        myFixture.configureFromExistingVirtualFile(child.virtualFile)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val context = contextAt(child, "get(")
        val parents = context.paths.parents
        assertEquals(listOf("'/v1'", "'/v2'"), parents.map { it.element.text })
        assertEquals(parents.map { parent.text.indexOf(it.element.text) }, parents.map { it.element.textOffset })
        assertTrue(parents.all { it.element.containingFile == parent })
        val urls = EndpointsProvider.URL_TARGET_INFO.getData(context.actionData(myFixture.editor))!!.toList()
        assertEquals(listOf("/api/v1/items/:id", "/api/v2/items/:id"), urls.map { it.path.getPresentation() })
        assertTrue(urls.all { it.methods == setOf("GET") })
        val actions = context.actions(myFixture.editor).getChildren(null)
        val titles = listOf("Find Usages", "Generate Request in HTTP Client: GET /api/v1/items/:id",
            "Generate Request in HTTP Client: GET /api/v2/items/:id", "Show All Endpoints of ${module.name}",
            "Go to Parent Context", "Copy /.../items/:id to Clipboard")
        assertEquals(titles, actions.map { it.templateText })
        assertTrue(actions.all { it.templatePresentation.icon != null })
        assertSame(AllIcons.Actions.Find, actions.first().templatePresentation.icon)
        val native = ActionManager.getInstance().getAction("com.intellij.httpClient.microservices.actions.HttpGenerateRequestFromEndpointsAction")
        assertSame(native.templatePresentation.icon, actions[1].templatePresentation.icon)
        assertSame(ParentContextIcons.menu, actions[4].templatePresentation.icon)
        val copy = actions.last() as DefaultActionGroup
        assertSame(AllIcons.Actions.Copy, copy.templatePresentation.icon)
        myFixture.testAction(copy.getChildren(null).single { it.templateText == "/api/v2/items/:id" })
        assertEquals("/api/v2/items/:id", CopyPasteManager.getInstance().getContents(DataFlavor.stringFlavor))
        val router = contextAt(parent, "Hono().basePath")
        assertEquals(listOf("/"), router.paths.fullPaths)
        assertEmpty(router.urlTargets.values)
        assertEmpty(router.paths.parents)
        assertEquals(module.name, router.moduleName)

        val doc = PsiDocumentManager.getInstance(project).getDocument(parent)!!
        WriteCommandAction.runWriteCommandAction(project) { doc.setText(parent.text.replace("'/v2'", "'/new'")) }
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        val updated = contextAt(child, "Hono()")
        assertEquals(setOf("'/v1'", "'/new'"), updated.paths.parents.map { it.element.text }.toSet())
        assertEquals(setOf("/api/v1", "/api/new"), updated.paths.fullPaths.toSet())
        assertEmpty(updated.urlTargets.values)
    }

    fun testRepeatedOuterMountsKeepEachCompleteUrlAndSkipEarlierSnapshots() {
        val file = myFixture.addFileToProject("routes.ts", """
            import { Hono } from 'hono'
            const leaf = new Hono().get('/item', handler)
            const group = new Hono()
            const app = new Hono().route('/early', group)
            group.route('/shared', leaf)
            app.route('/a', group).route('/b', group)
            app.route('/mirror', leaf)
            app.route('/mirror', leaf)
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val paths = contextAt(file, "get(").paths
        val targets = paths.parents
        assertEquals(listOf("/a/shared/item", "/b/shared/item", "/mirror/item", "/mirror/item"), targets.map { it.fullPath })
        assertEquals(listOf("'/shared'", "'/shared'", "'/mirror'", "'/mirror'"), targets.map { it.element.text })
        assertSame(targets[0].element, targets[1].element)
        assertTrue(targets[2].element.textOffset != targets[3].element.textOffset)
        assertEquals("▾ /.../item", paths.inlayText)
        val items = parentNavigationItems(targets)
        assertEquals(targets.map { it.fullPath }, items.map { it.presentation.presentableText })
        assertEquals(targets.map { it.element }, items.map { it.dereference() })
        assertSize(1, parentNavigationItems(targets.take(2)))
    }

    fun testTypedAndParenthesizedInlineRouterChains() {
        val file = myFixture.addFileToProject("inline.ts", """
            import { Hono as App } from 'hono'
            export const api = (
                new App<{ Variables: { name: string } }>()
                    .route('/api', (
                        new App().basePath('/v2')
                            .use('*', middleware)
                            .get('/first', handler)
                            .post('/second', handler)
                    ))
                    .delete('/health', handler)
            )
            other.route('/foreign', api)
            api.basePath(dynamic)
        """.trimIndent())
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val markers = myFixture.findAllGutters().filterIsInstance<LineMarkerGutterIconRenderer<*>>()
            .filter { it.tooltipText in setOf("Hono router actions", "Hono endpoint actions") }
            .map { it.lineMarkerInfo.element!!.textOffset }
        val sites = listOf("App<{", "route('/api'", "App().basePath", "basePath('/v2'", "get('/first'", "post('/second'", "delete('/health'")
        assertEquals(sites.map(file.text::indexOf).sorted(), markers.sorted())
        val root = contextAt(file, "App<{")
        assertEquals(listOf("/"), root.paths.fullPaths)
        assertEmpty(root.urlTargets.values)
        val mount = contextAt(file, "route('/api'")
        assertEquals(listOf("/api"), mount.paths.fullPaths)
        assertEmpty(mount.urlTargets.values)
        assertEquals(file.text.indexOf("api ="), mount.paths.parents.single().element.textOffset)
        assertEquals(listOf("/api/v2/first"), contextAt(file, "get('/first'").paths.fullPaths)
        assertEquals(listOf("/api/v2/second"), contextAt(file, "post('/second'").paths.fullPaths)
    }

    fun testChainedBasePathAliasesPreserveThePrefixOfEachView() {
        val file = myFixture.addFileToProject("views.ts", """
            import { Hono } from 'hono'
            const root = new Hono().basePath('/api')
            const one = root.basePath('/v1')
            const two = root.basePath('/v2')
            one.get('/item', handler)
            two.post('/item', handler)
        """.trimIndent())
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        for ((method, prefix) in listOf("get(" to "/v1", "post(" to "/v2")) {
            val target = contextAt(file, method).paths.parents.single()
            assertEquals("/api$prefix/item", target.fullPath)
            assertEquals(file.text.indexOf("'$prefix'"), target.element.textOffset)
        }
        val editor = myFixture.editor
        val hints = HonoParentCodeVisionProvider().computeForEditor(editor, file)
        val hint = hints.single { it.first.substring(file.text) == "'/v2'" }.second as ClickableTextCodeVisionEntry
        assertEquals("/api/v2", hint.text)
        hint.onClick(editor)
        PlatformTestUtil.waitWithEventsDispatching("Expected the basePath of the parent view", {
            editor.caretModel.offset == file.text.indexOf("'/api'")
        }, 10)
    }

    fun testCommonJsChildWithNoEndpointsStillNavigatesToItsSingleParent() {
        val child = myFixture.addFileToProject("child.cjs", """
            const { Hono: App } = require('hono')
            module.exports = new App()
        """.trimIndent())
        val parent = myFixture.addFileToProject("app.cjs", """
            const { Hono } = require('hono')
            const child = require('./child.cjs')
            new Hono().route('/child', child)
        """.trimIndent())
        myFixture.configureFromExistingVirtualFile(child.virtualFile)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        assertTrue(myFixture.findAllGutters().any { it.tooltipText == "Hono router actions" })
        val context = contextAt(child, "App()")
        assertEquals(listOf("/child"), context.paths.fullPaths)
        assertEmpty(context.urlTargets.values)
        val target = context.paths.parents.single()
        assertSame(parent, target.element.containingFile)
        assertEquals(parent.text.indexOf("'/child'"), target.element.textOffset)
        assertEquals(listOf("Find Usages", "Show All Endpoints of ${module.name}",
            "Go to Parent Context", "Copy /child to Clipboard"),
            context.actions(myFixture.editor).getChildren(null).map { it.templateText })
    }

    fun testEndpointSkipsMountsMadeBeforeItsRegistration() {
        val file = myFixture.addFileToProject("routes.ts", """
            import { Hono } from 'hono'
            const child = new Hono()
            const parent = new Hono().route('/early', child)
            child.get('/details', handler)
            parent.route('/late', child)
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val endpoint = contextAt(file, "get(")
        assertEquals("/late/details", endpoint.paths.fullPaths.single())
        assertEquals("'/late'", endpoint.paths.parents.single().element.text)
        assertSize(2, contextAt(file, "Hono()").paths.parents)
    }

    fun testTestMountsDoNotShowInEditorOrPolluteProductionRoutes() {
        val users = myFixture.addFileToProject("src/users.ts", """
            import { Hono } from 'hono'
            export const users = new Hono().get('/:id', handler)
        """.trimIndent())
        val app = myFixture.addFileToProject("src/app.ts", """
            import { Hono } from 'hono'
            import { users } from './users.js'
            export const app = new Hono().route('/api/users', users)
        """.trimIndent())
        val unitTest = myFixture.addFileToProject("src/users.test.ts", """
            import { Hono } from 'hono'
            import { users } from './users.js'
            new Hono().route('/api/users', users)
            new Hono().route('/', users)
            new Hono().get('/fake', handler)
        """.trimIndent())
        val dirTest = myFixture.addFileToProject("test/setup.ts", """
            import { Hono } from 'hono'
            import { users } from '../src/users.js'
            new Hono().route('/test-users', users)
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        myFixture.configureFromExistingVirtualFile(users.virtualFile)
        // Exercise Code Vision (mounts) before querying the route graph and endpoint groups.
        val hints = HonoParentCodeVisionProvider().computeForEditor(myFixture.editor, users)
            .associate { (range, entry) -> range.substring(users.text) to (entry as ClickableTextCodeVisionEntry).text }
        assertEquals(mapOf("'/:id'" to "/api/users/:id"), hints)
        val context = contextAt(users, "get(")
        assertEquals(listOf("/api/users/:id"), context.paths.fullPaths)
        assertSame(app, context.paths.parents.single().element.containingFile)
        val endpoints = HonoProjectModel.endpointGroups(project).associate { group ->
            group.file.virtualFile to group.endpoints.map { "${it.method} ${it.path}" }
        }
        assertEquals(mapOf(users.virtualFile to listOf("GET /api/users/:id")), endpoints)

        for (testFile in listOf(unitTest, dirTest)) {
            myFixture.configureFromExistingVirtualFile(testFile.virtualFile)
            val markers = myFixture.findAllGutters().filterIsInstance<LineMarkerGutterIconRenderer<*>>()
                .filter { it.tooltipText in setOf("Hono router actions", "Hono endpoint actions") }
            assertEmpty(testFile.virtualFile.path, markers)
            assertEmpty(testFile.virtualFile.path, HonoParentCodeVisionProvider().computeForEditor(myFixture.editor, testFile))
        }
    }

    fun testGutterSnapshotReusesCurrentStampAndInvalidatesOnCrossFileEdit() {
        val child = myFixture.addFileToProject("src/child.ts", """
            import { Hono } from 'hono'
            export const child = new Hono().get('/items', handler)
        """.trimIndent())
        val app = myFixture.addFileToProject("src/app.ts", """
            import { Hono } from 'hono'
            import { child } from './child.js'
            export const app = new Hono().route('/api', child)
        """.trimIndent())
        myFixture.configureFromExistingVirtualFile(child.virtualFile)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val marker = myFixture.findAllGutters().filterIsInstance<LineMarkerGutterIconRenderer<*>>()
            .single { it.tooltipText == "Hono endpoint actions" }
        val anchor = marker.lineMarkerInfo.element!!
        val site = HonoRouterResolver().navigationSite(gutterCall(anchor)!!)!!
        val snapshot = HonoGutterSnapshot.forSite(
            HonoProjectModel.modificationStamp(project),
            site,
            HonoProjectModel.routeGraph(project),
            module.name,
        )
        val menu = snapshot.resolveIfCurrent(project)
        assertNotNull(menu)
        assertEquals(listOf("/api/items"), menu!!.fullPaths)
        assertEquals(setOf("GET"), menu.urlTargets.getValue("/api/items").methods)

        val doc = PsiDocumentManager.getInstance(project).getDocument(app)!!
        WriteCommandAction.runWriteCommandAction(project) { doc.setText(app.text.replace("'/api'", "'/v2'")) }
        assertNull("Uncommitted cross-file edit must invalidate the snapshot fast path", snapshot.resolveIfCurrent(project))
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        assertNull(snapshot.resolveIfCurrent(project))
        assertEquals(listOf("/v2/items"), HonoGutterContext.forAnchor(anchor)!!.paths.fullPaths)

        @Suppress("UNCHECKED_CAST")
        val handler = marker.lineMarkerInfo.navigationHandler as GutterIconNavigationHandler<PsiElement>
        DumbModeTestUtils.runInDumbModeSynchronously(project) {
            handler.navigate(null, anchor)
        }
    }

    private fun contextAt(file: PsiFile, text: String): HonoGutterContext =
        HonoGutterContext.forAnchor(file.findElementAt(file.text.indexOf(text))!!)!!
}
