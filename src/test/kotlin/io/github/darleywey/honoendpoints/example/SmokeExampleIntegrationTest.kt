package io.github.darleywey.honoendpoints.example

import com.google.gson.JsonParser
import com.intellij.codeInsight.codeVision.CodeVisionHost
import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.codeInsight.codeVision.ui.model.CodeVisionListData
import com.intellij.codeInsight.daemon.LineMarkerInfo.LineMarkerGutterIconRenderer
import com.intellij.codeInsight.hints.codeVision.DaemonBoundCodeVisionProvider
import com.intellij.codeInsight.navigation.ItemWithPresentation
import com.intellij.codeInsight.navigation.actions.GotoDeclarationAction
import com.intellij.find.findUsages.FindUsagesHandler
import com.intellij.find.findUsages.FindUsagesHandlerFactory
import com.intellij.ide.util.EditSourceUtil
import com.intellij.l10n.LocalizationStateService
import com.intellij.lang.documentation.psi.psiDocumentationTargets
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.microservices.client.generator.ClientGenerator
import com.intellij.microservices.endpoints.EndpointsProvider
import com.intellij.microservices.endpoints.EndpointsViewOpener
import com.intellij.microservices.endpoints.ExternalEndpointsFilter
import com.intellij.microservices.endpoints.SearchScopeEndpointsFilter
import com.intellij.microservices.oas.OasHttpMethod
import com.intellij.microservices.oas.OasParameterIn
import com.intellij.microservices.url.Authority
import com.intellij.microservices.url.HTTP_SCHEMES
import com.intellij.microservices.url.UrlPath
import com.intellij.microservices.url.references.UrlPathReference
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.extensions.LoadingOrder
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.blockingContext
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.registry.Registry
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.platform.backend.documentation.AsyncDocumentation
import com.intellij.platform.backend.documentation.DocumentationData
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.testFramework.DumbModeTestUtils
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.TestModeFlags
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.utils.codeVision.CodeVisionTestCase
import com.intellij.util.ui.UIUtil
import io.github.darleywey.honoendpoints.HonoBundle
import io.github.darleywey.honoendpoints.endpoints.HonoClientGotoDeclarationHandler
import io.github.darleywey.honoendpoints.endpoints.HonoEndpointsProvider
import io.github.darleywey.honoendpoints.endpoints.HonoUrlTargetInfo
import io.github.darleywey.honoendpoints.gutter.HonoGutterContext
import io.github.darleywey.honoendpoints.gutter.HonoParentCodeVisionProvider
import io.github.darleywey.honoendpoints.gutter.actionData
import io.github.darleywey.honoendpoints.gutter.actions
import io.github.darleywey.honoendpoints.gutter.honoUsageTarget
import io.github.darleywey.honoendpoints.gutter.parentNavigationItems
import io.github.darleywey.honoendpoints.gutter.parentNavigationPopup
import io.github.darleywey.honoendpoints.model.HonoEndpointGroup
import kotlinx.coroutines.runBlocking
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JList

class SmokeExampleIntegrationTest : BasePlatformTestCase() {
    private val provider get() = EndpointsProvider.EP_NAME.extensionList.filterIsInstance<HonoEndpointsProvider>().single()
    private val codeVision get() = DaemonBoundCodeVisionProvider.extensionPoint.extensionList
        .filterIsInstance<HonoParentCodeVisionProvider>().single()

    override fun getTestDataPath(): String = requireNotNull(System.getProperty("hono.smoke.project")) {
        "Run the Gradle test task to prepare the example and its pinned Hono distribution."
    }

    override fun setUp() {
        super.setUp()
        myFixture.copyDirectoryToProject("", "")
        IndexingTestUtil.waitUntilIndexesAreReady(project)
    }

    private fun group(source: String): HonoEndpointGroup = provider.getEndpointGroups(project, ExternalEndpointsFilter)
        .single { it.file.virtualFile == myFixture.findFileInTempDir(source) }

    fun testEditorRendersEveryPathInTheRootAndMountedRouterChains() {
        Registry.get("editor.codeVision.new").setValue(true, testRootDisposable)
        TestModeFlags.set(CodeVisionHost.isCodeVisionTestKey, true, testRootDisposable)
        val previous = project.getUserData(CodeVisionHost.isCodeVisionTestKey)
        Disposer.register(testRootDisposable) { project.putUserData(CodeVisionHost.isCodeVisionTestKey, previous) }
        project.putUserData(CodeVisionHost.isCodeVisionTestKey, true)
        assertEditorHints("app.ts", mapOf(
            "basePath('/v1'" to "/child/v1", "route('/items'" to "/child/v1/items", "get('/health'" to "/child/v1/health",
            "export const app" to "/", "route('/child'" to "/child", "route('/mirror'" to "/mirror", "route('/'" to "/",
            "get('/hono-smoke/esm'" to "/hono-smoke/esm", "post('/hono-smoke/items'" to "/hono-smoke/items",
        ))
        assertEditorHints("routes/items.mjs", mapOf(
            "export const items" to "▾ /.../", "  '/:id'," to "▾ /.../:id", "get('/files/*'" to "▾ /.../files/*",
            "post('/'" to "▾ /.../", "put('/:id'" to "▾ /.../:id", "patch('/:id'" to "▾ /.../:id",
            "delete('/:id'" to "▾ /.../:id", "options('/'" to "▾ /.../",
        ))
    }

    private fun assertEditorHints(fileName: String, expected: Map<String, String>) {
        myFixture.configureFromExistingVirtualFile(myFixture.findFileInTempDir(fileName)!!)
        val file = myFixture.file
        myFixture.doHighlighting()
        val editor = myFixture.editor
        CodeVisionTestCase.waitForCodeVisionSync(editor, project.service<CodeVisionHost>(), testRootDisposable)
        val hints = editor.inlayModel.getBlockElementsInRange(0, file.textLength).flatMap { block ->
            block.getUserData(CodeVisionListData.KEY)?.visibleLens.orEmpty().filter { it.providerId == codeVision.id }.map {
                assertTrue(block.properties.isShownAbove)
                editor.document.getLineNumber(block.offset) to (it as ClickableTextCodeVisionEntry).text
            }
        }
        val lines = expected.map { (source, label) ->
            val offset = file.text.indexOf(source)
            assertTrue("Missing source in $fileName: $source", offset >= 0)
            editor.document.getLineNumber(offset) to label
        }
        assertEquals(fileName, lines.sortedBy { it.first }, hints.sortedBy { it.first })
    }

    fun testRouterGlobesUseOnlyTheCurrentRouterPath() {
        myFixture.configureFromExistingVirtualFile(myFixture.findFileInTempDir("app.ts")!!)
        val file = myFixture.file
        val editor = myFixture.editor
        val routers = myFixture.findAllGutters().filterIsInstance<LineMarkerGutterIconRenderer<*>>()
            .filter { it.tooltipText == HonoBundle.message("navigation.router.tooltip") }
            .mapNotNull { it.lineMarkerInfo.element }
        val expected = mapOf("App()\n  .route('/child'" to "/", "App().basePath" to "/child",
            "basePath('/v1'" to "/child/v1", "route('/items'" to "/child/v1/items",
            "route('/child'" to "/child", "route('/mirror'" to "/mirror", "route('/'" to "/")
        for ((source, path) in expected) {
            val anchor = routers.singleOrNull { it.textOffset == file.text.indexOf(source) }
            assertNotNull("Missing router globe on $source", anchor)
            val context = HonoGutterContext.forAnchor(anchor!!)!!
            val targets = EndpointsProvider.URL_TARGET_INFO.getData(context.actionData(editor))!!.toList()
            val actions = context.actions(editor).getChildren(null)
            val generate = actions.filter { it.templateText?.startsWith(HonoBundle.message("navigation.http.request", "")) == true }
            if (path in setOf("/mirror", "/child/v1/items")) {
                assertEquals(path, targets.single().path.getPresentation())
                assertEquals(setOf("POST", "OPTIONS"), targets.single().methods)
                assertTrue(generate.single().templateText!!.endsWith(" $path"))
            } else {
                assertEmpty(targets)
                assertEmpty(generate)
            }
            val copy = actions.single { it.templateText == HonoBundle.message("navigation.copy.path", path) }
            myFixture.testAction(copy)
            assertEquals(path, CopyPasteManager.getInstance().getContents(DataFlavor.stringFlavor))
        }
        assertTrue("The explicit ./app.cjs import must resolve beside app.ts", group("app.cjs").endpoints.single().mounted)
    }

    fun testRouterHttpClientRequestUsesTheMountPrefix() {
        myFixture.configureFromExistingVirtualFile(myFixture.findFileInTempDir("app.ts")!!)
        val file = myFixture.file
        val anchor = file.findElementAt(file.text.indexOf("route('/mirror'"))!!
        val context = HonoGutterContext.forAnchor(anchor)!!
        assertEquals(setOf("POST", "OPTIONS"), context.urlTargets.getValue("/mirror").methods)
        val editor = myFixture.editor
        val request = context.actions(editor).getChildren(null).single {
            it.templateText?.startsWith(HonoBundle.message("navigation.http.request", "")) == true
        }
        request.actionPerformed(TestActionEvent.createTestEvent(request, context.actionData(editor)))
        val editors = FileEditorManager.getInstance(project)
        PlatformTestUtil.waitWithEventsDispatching("Expected HTTP Client to generate a request for the router prefix", {
            val active = editors.selectedTextEditor ?: return@waitWithEventsDispatching false
            FileDocumentManager.getInstance().getFile(active.document)?.name == "generated-requests.http" &&
                active.document.text.lineSequence().any { it.trimEnd().endsWith("/mirror") }
        }, 10)
        val requests = editors.selectedTextEditor!!.document.text.lines().filter {
            it.substringBefore(' ') in setOf("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "HEAD")
        }
        assertNotEmpty(requests)
        assertTrue(requests.toString(), requests.all { it.trimEnd().endsWith("/mirror") })
        assertEquals(setOf("POST", "OPTIONS"), requests.map { it.substringBefore(' ') }.toSet())
    }

    fun testFindUsagesMatchesConcreteParameterAndWildcardRequests() {
        val inventory = group("routes/items.mjs")
        myFixture.configureFromExistingVirtualFile(inventory.file.virtualFile)
        val requests = myFixture.findFileInTempDir("requests.http")!!
        val document = FileDocumentManager.getInstance().getDocument(requests)!!
        val lines = document.text.lines()
        for ((pattern, expected) in mapOf(
            "/mirror/:id" to "GET http://localhost:3000/mirror/42",
            "/child/v1/items/:id" to "GET http://localhost:3000/child/v1/items/42",
            "/mirror/files/*" to "GET http://localhost:3000/mirror/files/docs/readme",
        )) {
            val route = inventory.endpoints.single { it.method == "GET" && it.path == pattern }
            val method = provider.getDocumentationElement(inventory, route) as JSReferenceExpression
            val context = HonoGutterContext.forAnchor(method.referenceNameElement!!)!!
            val find = context.actions(myFixture.editor).getChildren(null)
                .single { it.templateText == HonoBundle.message("navigation.find.usages") } as DefaultActionGroup
            val target = captureUsageTarget(find.getChildren(null).single { it.templateText == pattern })
            val found = myFixture.findUsages(target).filter { it.virtualFile == requests }
                .map { lines[document.getLineNumber(it.navigationOffset)] }.toSet()
            assertEquals(pattern, setOf(expected), found)
        }
    }

    fun testPatternSearchWithoutAFixedSegmentAndWithParameterConstraints() {
        val urls = listOf("/42", "/users", "/users/42", "/users/bad", "/one/42/detail", "/one/no/detail")
        assertPathUsages(urls, mapOf(
            "/:id" to setOf("/42", "/users"),
            "/users/:id?" to setOf("/users", "/users/42", "/users/bad"),
            "/one/:id{[0-9]+}/detail" to setOf("/one/42/detail"),
        ))
    }

    fun testWildcardDepthDependsOnItsPosition() {
        val urls = listOf("/files", "/files/", "/files/meta", "/files/a/meta", "/files/a/b/meta", "/files//meta")
        assertPathUsages(urls, mapOf(
            "/files/*/meta" to setOf("/files/a/meta"),
            "/files/*" to urls.toSet(),
            "/files/*/:id{[0-9]+}?" to urls.toSet(),
        ))
    }

    fun testOptionalParametersMatchOnlyRegisteredPrefixes() {
        val urls = listOf(
            "", // HTTP Client supplies a root path reference for GET http://localhost.
            "/users", "/users/red", "/users/42", "/users/red/42", "/users/red/profile", "/users/red/profile/42",
        )
        assertPathUsages(urls, mapOf(
            "/users/:team{[a-z]+}?/:id{[0-9]+}?" to setOf("/users", "/users/red", "/users/red/42"),
            "/users/:team{[a-z]+}?/profile/:id{[0-9]+}?" to
                setOf("/users", "/users/red", "/users/red/profile", "/users/red/profile/42"),
            "/:team{[a-z]+}?/profile/:id{[0-9]+}?" to setOf("/", "/users"),
        ))
    }

    private fun assertPathUsages(urls: List<String>, expectedByPattern: Map<String, Set<String>>) {
        val file = myFixture.addFileToProject("patterns.http", urls.joinToString("\n\n###\n") { "GET http://localhost$it" })
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val scope = GlobalSearchScope.fileScope(file)
        val doc = FileDocumentManager.getInstance().getDocument(file.virtualFile)!!
        for ((pattern, expected) in expectedByPattern) {
            val target = requireNotNull(honoUsageTarget(project, pattern))
            val hits = ReferencesSearch.search(target, scope).findAll().map { ref ->
                val offset = ref.element.textRange.startOffset + ref.rangeInElement.startOffset
                doc.text.lines()[doc.getLineNumber(offset)].substringAfter("localhost").ifEmpty { "/" }
            }.toSet()
            assertEquals(pattern, expected, hits)
        }
    }

    fun testRegisteredEndpointsMatchTheRuntimeContractAndNavigateToSource() {
        assertNotNull(myFixture.findFileInTempDir("runtime.test.mjs"))
        val contract = JsonParser.parseString(VfsUtilCore.loadText(myFixture.findFileInTempDir("expected-routes.json")!!)).asJsonObject
        assertEquals(EndpointsProvider.Status.AVAILABLE, provider.getStatus(project))
        val groups = provider.getEndpointGroups(project, ExternalEndpointsFilter).toList()
        assertEquals(contract.keySet().map { myFixture.findFileInTempDir(it) }.toSet(), groups.map { it.file.virtualFile }.toSet())
        for ((source, routes) in contract.entrySet()) {
            val group = group(source)
            val endpoints = provider.getEndpoints(group).toList()
            assertEquals(source, routes.asJsonObject.keySet().sorted(), endpoints.map { "${it.method} ${it.path}" }.sorted())
            for (endpoint in endpoints) {
                assertTrue(provider.isValidEndpoint(group, endpoint))
                val target = provider.getNavigationElement(group, endpoint)
                val call = endpoint.source as JSCallExpression
                assertSame(call.arguments.first(), target)
                val descriptor = EditSourceUtil.getDescriptor(target) as OpenFileDescriptor
                try {
                    assertEquals(group.file.virtualFile, descriptor.file)
                    assertEquals(target.textOffset, descriptor.offset)
                } finally {
                    descriptor.dispose()
                }
                val url = provider.getUrlTargetInfo(group, endpoint).single()
                assertEquals(UrlPath.fromExactString(endpoint.path), url.path)
                assertEquals(setOf(endpoint.method), url.methods)
                assertEquals(HTTP_SCHEMES, url.schemes)
                assertEquals("localhost:3000", (url.authorities.single() as Authority.Exact).text)
                assertSame(target, url.resolveToPsiElement())
                assertSame(call.methodExpression, provider.getDocumentationElement(group, endpoint))
                assertSame(call.methodExpression, url.documentationPsiElement)
            }
        }
    }

    fun testOpenApiDocumentationAndNativeClientExamples() {
        val group = group("routes/items.mjs")
        val get = group.endpoints.single { it.method == "GET" && it.path == "/mirror/:id" }
        val spec = provider.getOpenApiSpecification(group, get)
        val path = spec.paths.single()
        assertEquals("/mirror/{id}", path.path)
        val operation = path.operations.single()
        assertEquals(OasHttpMethod.GET, operation.method)
        assertEquals("Look up an item", operation.summary)
        assertEquals("Returns the identifier captured by the mounted route.", operation.description)
        assertEquals(listOf("Inventory"), operation.tags)
        val id = operation.parameters.single()
        assertEquals("id", id.name)
        assertEquals(OasParameterIn.PATH, id.inPlace)
        assertTrue(id.isRequired)
        val wildcard = group.endpoints.single { it.path == "/mirror/files/*" }
        val wildcardPath = provider.getOpenApiSpecification(group, wildcard).paths.single()
        assertEquals("/mirror/files/{*}", wildcardPath.path)
        assertEquals("*", wildcardPath.operations.single().parameters.single().name)

        val post = group.endpoints.single { it.method == "POST" && it.path == "/mirror" }
        val postSpec = provider.getOpenApiSpecification(group, post)
        val generators = ClientGenerator.EP_NAME.extensionList.associateBy { it.title }
        for ((title, command) in mapOf("JavaScript Fetch" to "fetch(", "cURL" to "curl")) {
            val text = requireNotNull(generators.getValue(title).generate(project, postSpec)) { "No $title example" }.text
            assertTrue("$title: $text", text.contains(command) && text.contains("/mirror") && text.contains("POST"))
        }
    }

    fun testNativeQuickDocumentationMatchesTheEditorOnAnInstalledHonoMethod() {
        val group = group("app.ts")
        val route = group.endpoints.single { it.method == "POST" && it.path == "/hono-smoke/items" }
        val ref = provider.getDocumentationElement(group, route) as JSReferenceExpression
        val declaration = ref.resolve()
        assertTrue("Expected the npm declaration, got $declaration",
            declaration?.containingFile?.virtualFile?.path?.contains("/node_modules/hono/") == true)
        val hover = render(psiDocumentationTargets(ref, ref.referenceNameElement).single())
        val panel = render(psiDocumentationTargets(ref, null).single())
        assertTrue("Missing Hono signature: $hover", hover.contains("handler", ignoreCase = true))
        assertEquals(hover, panel)
    }

    @Suppress("DEPRECATION")
    private fun render(target: DocumentationTarget): String = runBlocking {
        val result = blockingContext { target.computeDocumentation() }
        val completed = if (result is AsyncDocumentation) result.supplier() else result
        (completed as DocumentationData).html
    }

    fun testGutterActionsUseTheSelectedMountAndFindItsHttpUsage() {
        val group = group("routes/items.mjs")
        myFixture.configureFromExistingVirtualFile(group.file.virtualFile)
        val route = group.endpoints.single { it.method == "POST" && it.path == "/mirror" }
        val ref = provider.getDocumentationElement(group, route) as JSReferenceExpression
        val marker = myFixture.findAllGutters().filterIsInstance<LineMarkerGutterIconRenderer<*>>()
            .single { it.lineMarkerInfo.element == ref.referenceNameElement && it.tooltipText == HonoBundle.message("navigation.endpoint.tooltip") }
        val context = HonoGutterContext.forAnchor(marker.lineMarkerInfo.element!!)!!
        assertEquals(listOf("'/items'", "'/mirror'"), context.paths.parents.map { it.element.text })
        assertTrue(context.paths.parents.all { it.element.containingFile.virtualFile == myFixture.findFileInTempDir("app.ts") })
        val editor = myFixture.editor
        val actions = context.actions(editor).getChildren(null)
        val copy = actions.single { it.templateText == HonoBundle.message("navigation.copy.path", "/.../") } as DefaultActionGroup
        myFixture.testAction(copy.getChildren(null).single { it.templateText == "/mirror" })
        assertEquals("/mirror", CopyPasteManager.getInstance().getContents(DataFlavor.stringFlavor))

        val find = actions.single { it.templateText == HonoBundle.message("navigation.find.usages") } as DefaultActionGroup
        assertEquals(listOf("/child/v1/items", "/mirror"), find.getChildren(null).map { it.templateText })
        val target = captureUsageTarget(find.getChildren(null).single { it.templateText == "/mirror" })
        val requests = myFixture.findFileInTempDir("requests.http")!!
        val usages = myFixture.findUsages(target).filter { it.virtualFile == requests }
        val document = FileDocumentManager.getInstance().getDocument(requests)!!
        val lines = document.text.lines()
        val found = usages.map { lines[document.getLineNumber(it.navigationOffset)] }.toSet()
        assertTrue(found.toString(), found.containsAll(listOf("POST http://localhost:3000/mirror", "OPTIONS http://localhost:3000/mirror")))
        assertTrue("Find Usages included a different mount: $found", found.all { it.contains("localhost:3000/mirror") })

        var openedFilter: List<String?>? = null
        project.messageBus.connect(testRootDisposable).subscribe(EndpointsViewOpener.TOPIC, object : EndpointsViewOpener {
            override fun showEndpoints(filter: String?) = Unit
            override fun showEndpoints(module: String?, framework: String?, filter: String?) {
                openedFilter = listOf(module, framework, filter)
            }
        })
        val show = actions.single { it.templateText == HonoBundle.message("navigation.show.endpoints", module.name) }
        myFixture.testAction(show)
        assertEquals(listOf(module.name, "Hono", null), openedFilter)
        val generate = actions.single { it.templateText == HonoBundle.message("navigation.http.request", "POST /mirror") }
        generate.actionPerformed(TestActionEvent.createTestEvent(generate, context.actionData(editor)))
        val editors = FileEditorManager.getInstance(project)
        PlatformTestUtil.waitWithEventsDispatching("Expected HTTP Client to open a request for the selected mount", {
            val selected = editors.selectedTextEditor ?: return@waitWithEventsDispatching false
            FileDocumentManager.getInstance().getFile(selected.document)?.name == "generated-requests.http" &&
                selected.document.text.lineSequence().any { it.startsWith("POST ") && it.endsWith("/mirror") }
        }, 10)
        val generatedLines = editors.selectedTextEditor!!.document.text.lineSequence()
        assertFalse("The other mount was also generated", generatedLines.any { it.startsWith("POST ") && it.endsWith("/child/v1/items") })
    }

    /** Hand the gutter's actual target to the fixture's native usage search without opening a results window. */
    private fun captureUsageTarget(action: AnAction): PsiElement {
        val selected = AtomicReference<PsiElement>()
        val capture = object : FindUsagesHandlerFactory() {
            override fun canFindUsages(element: PsiElement) = element.project == project
            override fun createFindUsagesHandler(element: PsiElement, forHighlightUsages: Boolean): FindUsagesHandler {
                selected.set(element)
                return FindUsagesHandler.NULL_HANDLER
            }
        }
        val disposable = Disposer.newDisposable()
        try {
            project.extensionArea.getExtensionPoint(FindUsagesHandlerFactory.EP_NAME)
                .registerExtension(capture, LoadingOrder.FIRST, disposable)
            myFixture.testAction(action)
            PlatformTestUtil.waitWithEventsDispatching("The gutter did not start Find Usages", { selected.get() != null }, 10)
        } finally {
            Disposer.dispose(disposable)
        }
        return requireNotNull(selected.get())
    }

    fun testParentChooserShowsEachFullUrlBesideItsImmediateMount() {
        val inventory = group("routes/items.mjs")
        myFixture.configureFromExistingVirtualFile(inventory.file.virtualFile)
        val route = inventory.endpoints.single { it.method == "GET" && it.path == "/mirror/:id" }
        val method = provider.getDocumentationElement(inventory, route) as JSReferenceExpression
        val targets = HonoGutterContext.forAnchor(method.referenceNameElement!!)!!.paths.parents
        val popup = parentNavigationPopup(parentNavigationItems(targets), HonoBundle.message("navigation.parent.chooser"))
        try {
            val list = requireNotNull(UIUtil.findComponentOfType(popup.content, JList::class.java))
            val rows = (0 until list.model.size).map { list.model.getElementAt(it) as ItemWithPresentation }
            assertEquals(mapOf("/child/v1/items/:id" to "'/items'", "/mirror/:id" to "'/mirror'"),
                rows.associate { it.presentation.presentableText to it.dereference()?.text })
            list.selectedIndex = rows.indexOfFirst { it.presentation.presentableText == "/mirror/:id" }
            val selected = list.selectedValue as ItemWithPresentation
            val app = myFixture.findFileInTempDir("app.ts")!!
            val doc = FileDocumentManager.getInstance().getDocument(app)!!
            WriteCommandAction.runWriteCommandAction(project) { doc.insertString(0, "// parent mount moved\n") }
            PsiDocumentManager.getInstance(project).commitDocument(doc)
            assertEquals(doc.text.indexOf("'/mirror'"), selected.dereference()?.textOffset)
            popup.closeOk(null)
            PlatformTestUtil.waitWithEventsDispatching("Expected the selected /mirror mount in app.ts", {
                FileEditorManager.getInstance(project).selectedTextEditor?.let {
                    it.document == doc && it.caretModel.offset == doc.text.indexOf("'/mirror'")
                } == true
            }, 10)
        } finally {
            if (!popup.isDisposed) Disposer.dispose(popup)
        }
    }

    fun testCodeVisionAndEndpointCacheFollowCrossFileMountChanges() {
        val inventory = group("routes/items.mjs")
        val items = inventory.file
        myFixture.configureFromExistingVirtualFile(items.virtualFile)
        val editor = myFixture.editor
        val hints = codeVision.computeForEditor(editor, items)
        val paths = inventory.endpoints.map { it.target.textRange }.toSet()
        assertSize(paths.size + 1, hints)
        assertEquals("items", hints.single { it.first !in paths }.first.substring(items.text))
        assertEquals(paths, hints.map { it.first }.filter { it in paths }.toSet())
        assertEquals(setOf("▾ /.../", "▾ /.../:id", "▾ /.../files/*"),
            hints.map { (it.second as ClickableTextCodeVisionEntry).text }.toSet())
        val itemPath = inventory.endpoints.single { it.method == "GET" && it.path == "/mirror/:id" }.target.textRange
        val entry = hints.single { it.first == itemPath }.second as ClickableTextCodeVisionEntry
        val main = group("app.ts").file
        val docs = PsiDocumentManager.getInstance(project)
        val doc = docs.getDocument(main)!!
        val before = provider.getModificationTracker(project).modificationCount
        WriteCommandAction.runWriteCommandAction(project) { doc.setText(doc.text.replace("  .route('/mirror', inventory)\n", "")) }
        docs.commitAllDocuments()
        assertTrue(provider.getModificationTracker(project).modificationCount > before)
        val after = group("routes/items.mjs").endpoints
        assertTrue(after.isNotEmpty() && after.all { it.path.startsWith("/child/v1/items") })
        val updated = codeVision.computeForEditor(editor, items)
        assertEquals(hints.map { it.first }.toSet(), updated.map { it.first }.toSet())
        val mountedPaths = after.associate { it.target.textRange to it.path }
        for ((range, hint) in updated) {
            assertEquals(mountedPaths[range] ?: "/child/v1/items", (hint as ClickableTextCodeVisionEntry).text)
        }
        entry.onClick(editor)
        PlatformTestUtil.waitWithEventsDispatching("Expected the surviving .route('/items', inventory) mount", {
            FileEditorManager.getInstance(project).selectedTextEditor?.let {
                it.document == doc && it.caretModel.offset == doc.text.indexOf("'/items'")
            } == true
        }, 10)
        val parentEditor = FileEditorManager.getInstance(project).selectedTextEditor!!
        val parentHints = codeVision.computeForEditor(parentEditor, main)
        assertEquals(mapOf("'/v1'" to "/child/v1", "'/items'" to "/child/v1/items", "'/health'" to "/child/v1/health",
            "app" to "/", "'/child'" to "/child", "'/'" to "/", "'/hono-smoke/esm'" to "/hono-smoke/esm",
            "'/hono-smoke/items'" to "/hono-smoke/items"),
            parentHints.associate { it.first.substring(main.text) to (it.second as ClickableTextCodeVisionEntry).text })
        for (parent in listOf("'/v1'", "'/child'", "app = new App()")) {
            val hint = parentHints.single { it.first.startOffset == parentEditor.caretModel.offset }.second
            (hint as ClickableTextCodeVisionEntry).onClick(parentEditor)
            PlatformTestUtil.waitWithEventsDispatching("Expected the next path literal at $parent", {
                parentEditor.caretModel.offset == doc.text.indexOf(parent)
            }, 10)
        }
        DumbModeTestUtils.runInDumbModeSynchronously(project) {
            assertEmpty(provider.getEndpointGroups(project, ExternalEndpointsFilter).toList())
            assertEmpty(codeVision.computeForEditor(editor, items))
        }
        assertEquals(after.map { it.path }, group("routes/items.mjs").endpoints.map { it.path })
    }

    fun testFileDiagnosticsReportLocalAndMountedRouteCounts() {
        val file = group("routes/items.mjs").file.virtualFile
        val data = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).add(CommonDataKeys.VIRTUAL_FILE, file).build()
        val action = ActionManager.getInstance().getAction("io.github.darleywey.honoendpoints.diagnostics.CopyFileDiagnostics")
        TestDialogManager.setTestDialog(TestDialog.OK, testRootDisposable)
        val clipboard = CopyPasteManager.getInstance()
        clipboard.setContents(StringSelection(""))
        action.actionPerformed(TestActionEvent.createTestEvent(action, data))
        PlatformTestUtil.waitWithEventsDispatching("Expected diagnostics for items.mjs", {
            clipboard.getContents<String>(DataFlavor.stringFlavor)?.contains(file.path) == true
        }, 10)
        val report = clipboard.getContents<String>(DataFlavor.stringFlavor)!!
        assertTrue(report, report.contains("File analysis routes: 7"))
        assertTrue(report, report.contains("Project model routes in file: 14"))
        assertTrue(report, report.contains("Mounted routes in file: 14"))
        assertFalse(report.contains("/mirror/"))
    }

    fun testScannerBoundariesAndManifestFreeDiscovery() {
        WriteCommandAction.runWriteCommandAction(project) { myFixture.findFileInTempDir("package.json")!!.delete(this) }
        myFixture.copyFileToProject("cases/static-analysis.js.fixture", "boundaries.js")
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        assertEquals(EndpointsProvider.Status.AVAILABLE, provider.getStatus(project))
        val routes = group("boundaries.js").endpoints
        assertEquals(listOf("HEAD /explicit-head"), routes.map { "${it.method} ${it.path}" })
    }

    fun testScopeAndRootChangesOnMountedModule() {
        val items = myFixture.findFileInTempDir("routes/items.mjs")!!
        val filter = object : SearchScopeEndpointsFilter {
            override val contentSearchScope = GlobalSearchScope.fileScope(project, items)
            override val transitiveSearchScope = contentSearchScope
        }
        val library = PsiTestUtil.addProjectLibrary(module, "smoke-js-library", emptyList(), listOf(items.parent))
        try {
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            assertTrue(ProjectFileIndex.getInstance(project).isInLibrarySource(items))
            val included = provider.getEndpointGroups(project, filter).single()
            assertEquals(items, included.file.virtualFile)
            assertSize(14, included.endpoints)
            PsiTestUtil.addExcludedRoot(module, items.parent)
            try {
                IndexingTestUtil.waitUntilIndexesAreReady(project)
                assertEmpty(provider.getEndpointGroups(project, filter).toList())
                assertSize(1, group("app.cjs").endpoints)
            } finally {
                PsiTestUtil.removeExcludedRoot(module, items.parent)
            }
            assertSize(14, provider.getEndpointGroups(project, filter).single().endpoints)
        } finally {
            PsiTestUtil.removeLibrary(module, library)
        }
    }

    @Suppress("DEPRECATION")
    fun testNavigationUiInEnglishAndSimplifiedChinese() {
        val group = group("routes/items.mjs")
        myFixture.configureFromExistingVirtualFile(group.file.virtualFile)
        val editor = myFixture.editor
        val get = group.endpoints.single { it.method == "GET" && it.path == "/mirror/:id" }
        val reference = provider.getDocumentationElement(group, get) as JSReferenceExpression
        val context = HonoGutterContext.forAnchor(reference.referenceNameElement!!)!!
        val locales = requireNotNull(LocalizationStateService.getInstance())
        val previous = locales.selectedLocale
        try {
            for (locale in listOf("en", "zh-CN")) {
                locales.setSelectedLocale(locale, true)
                HonoBundle.clearLocaleCache()
                val chinese = locale == "zh-CN"
                val titles = context.actions(editor).getChildren(null).map { it.templateText }
                assertEquals(if (chinese) "查找用法" else "Find Usages", titles.first())
                assertTrue(titles.contains(if (chinese) "转到父上下文" else "Go to Parent Context"))
                assertTrue(titles.contains(if (chinese) "在 HTTP 客户端中生成请求: GET /mirror/:id"
                    else "Generate Request in HTTP Client: GET /mirror/:id"))
                val hint = codeVision.computeForEditor(editor, group.file)
                    .single { it.first == get.target.textRange }.second as ClickableTextCodeVisionEntry
                assertEquals("▾ /.../:id", hint.text)
                assertEquals(if (chinese) "选择导航上下文" else "Choose Navigation Context", HonoBundle.message("navigation.parent.chooser"))
            }
        } finally {
            locales.setSelectedLocale(previous, true)
            HonoBundle.clearLocaleCache()
        }
    }

    fun testClientExamplesNavigateAndFindUsagesEndToEndWithoutClientGutters() {
        val psiManager = PsiManager.getInstance(project)
        fun psi(path: String): PsiFile = psiManager.findFile(myFixture.findFileInTempDir(path)!!)!!
        fun offset(file: PsiFile, snippet: String): Int {
            val index = file.text.indexOf(snippet)
            assertTrue("Missing '$snippet' in ${file.virtualFile.path}", index >= 0)
            assertEquals("Ambiguous '$snippet' in ${file.virtualFile.path}", index, file.text.lastIndexOf(snippet))
            return index
        }
        fun routeTarget(file: PsiFile, snippet: String, literal: String): Pair<String, Int> {
            val pos = file.text.indexOf(literal, offset(file, snippet))
            assertTrue("Missing '$literal' in '$snippet'", pos >= 0)
            return file.virtualFile.path to pos
        }

        val appFile = psi("app.ts")
        val cjsFile = psi("app.cjs")
        val itemsFile = psi("routes/items.mjs")
        val fetchFile = psi("clients/fetch-client.ts")
        val hcFile = psi("clients/hc-client.ts")
        val proxyFile = psi("clients/proxy-client.ts")
        val testingFile = psi("clients/testing-client.ts")

        val honoTooltips = setOf(
            HonoBundle.message("navigation.endpoint.tooltip"),
            HonoBundle.message("navigation.router.tooltip"),
        )
        for (clientFile in listOf(fetchFile, hcFile, proxyFile, testingFile)) {
            myFixture.configureFromExistingVirtualFile(clientFile.virtualFile)
            val gutters = myFixture.findAllGutters().filterIsInstance<LineMarkerGutterIconRenderer<*>>()
                .filter { it.tooltipText in honoTooltips }
            assertEmpty("Unexpected Hono gutter markers in ${clientFile.name}: $gutters", gutters)
        }

        val esmTarget = routeTarget(appFile, ".get('/hono-smoke/esm'", "'/hono-smoke/esm'")
        val smokeItemsTarget = routeTarget(appFile, ".post('/hono-smoke/items'", "'/hono-smoke/items'")
        val healthTarget = routeTarget(appFile, "child.get('/health'", "'/health'")
        val cjsTarget = routeTarget(cjsFile, "app.get('/hono-smoke/cjs'", "'/hono-smoke/cjs'")
        val getIdTarget = routeTarget(itemsFile, "router.get(\n  '/:id'", "'/:id'")
        val putIdTarget = routeTarget(itemsFile, ".put('/:id'", "'/:id'")
        val patchIdTarget = routeTarget(itemsFile, ".patch('/:id'", "'/:id'")
        val deleteIdTarget = routeTarget(itemsFile, ".delete('/:id'", "'/:id'")
        val postRootTarget = routeTarget(itemsFile, ".post('/'", "'/'")
        val optionsRootTarget = routeTarget(itemsFile, ".options('/'", "'/'")
        val filesTarget = routeTarget(itemsFile, ".get('/files/*'", "'/files/*'")
        val allIdTargets = setOf(getIdTarget, putIdTarget, patchIdTarget, deleteIdTarget)

        fun assertUrlGoto(file: PsiFile, snippet: String, token: String, expected: Set<Pair<String, Int>>, checkAtEnd: Boolean = true) {
            myFixture.configureFromExistingVirtualFile(file.virtualFile)
            val pos = file.text.indexOf(token, offset(file, snippet))
            assertTrue("Missing '$token' in '$snippet'", pos >= 0)
            val leaf = file.findElementAt(pos)!!
            val literal = leaf.parent as? JSLiteralExpression ?: leaf.parent.parent as JSLiteralExpression
            val local = pos - literal.textRange.startOffset
            val refs = literal.references.filterIsInstance<UrlPathReference>().let { all ->
                val covering = all.filter { it.rangeInElement.containsOffset(local) }.ifEmpty { all }
                if (checkAtEnd) covering.filter { it.isAtEnd } else covering
            }
            assertTrue("Expected UrlPathReference at '$snippet'", refs.isNotEmpty())
            val resolved = refs.flatMap { it.unifiedPomTarget?.resolvedTargets.orEmpty() }
                .mapNotNull { it.resolveToPsiElement() }
                .map { it.containingFile.virtualFile.path to it.textOffset }.toSet()
            assertEquals("URL resolution mismatch for '$snippet'", expected, resolved)
            assertNotEmpty(GotoDeclarationAction.findAllTargetElements(project, myFixture.editor, pos).toList())
        }

        fun rpcGoto(file: PsiFile, snippet: String, token: String): List<PsiElement> {
            myFixture.configureFromExistingVirtualFile(file.virtualFile)
            val pos = file.text.indexOf(token, offset(file, snippet))
            assertTrue("Missing '$token' in '$snippet'", pos >= 0)
            return HonoClientGotoDeclarationHandler()
                .getGotoDeclarationTargets(file.findElementAt(pos), pos, myFixture.editor)?.toList().orEmpty()
        }

        fun assertRpcGoto(file: PsiFile, snippet: String, token: String, expected: Set<Pair<String, Int>>) {
            val actual = rpcGoto(file, snippet, token).map { it.containingFile.virtualFile.path to it.textOffset }.toSet()
            assertEquals("RPC goto mismatch for '$snippet' at '$token'", expected, actual)
        }

        // fetch-client.ts
        assertUrlGoto(fetchFile, "fetch('/hono-smoke/esm')", "esm", setOf(esmTarget))
        assertUrlGoto(fetchFile, "fetch('/hono-smoke/items',", "items", setOf(smokeItemsTarget))
        assertUrlGoto(fetchFile, "fetch('http://localhost:3000/hono-smoke/cjs')", "cjs", setOf(cjsTarget))
        assertUrlGoto(fetchFile, "fetch('/child/v1/health')", "health", setOf(healthTarget))
        assertUrlGoto(fetchFile, "fetch('/mirror/42')", "42", allIdTargets)
        assertUrlGoto(fetchFile, "fetch(`/mirror/", "mirror", allIdTargets, checkAtEnd = false)
        assertUrlGoto(fetchFile, "fetch('/child/v1/items/42')", "42", allIdTargets)
        assertUrlGoto(fetchFile, "fetch('/mirror/files/docs/readme')", "readme", setOf(filesTarget))
        assertUrlGoto(fetchFile, "fetch('/mirror', {\n    method: 'POST'", "mirror", setOf(postRootTarget, optionsRootTarget))

        // hc-client.ts
        assertRpcGoto(hcFile, "client['hono-smoke'].esm.${'$'}get()", "${'$'}get", setOf(esmTarget))
        run {
            // Also verify end-to-end platform GotoDeclarationAction dispatch with plugin.xml order="first" and real hono types.
            myFixture.configureFromExistingVirtualFile(hcFile.virtualFile)
            val pos = hcFile.text.indexOf("${'$'}get", offset(hcFile, "client['hono-smoke'].esm.${'$'}get()"))
            val platformTargets = GotoDeclarationAction.findAllTargetElements(project, myFixture.editor, pos)
                .map { it.containingFile.virtualFile.path to it.textOffset }.toSet()
            assertEquals(setOf(esmTarget), platformTargets)
        }
        assertRpcGoto(hcFile, "client['hono-smoke'].cjs.${'$'}get()", "${'$'}get", setOf(cjsTarget))
        assertRpcGoto(hcFile, "client['hono-smoke'].items.${'$'}post()", "${'$'}post", setOf(smokeItemsTarget))
        assertRpcGoto(hcFile, "client.child.v1.health.${'$'}get()", "${'$'}get", setOf(healthTarget))
        assertRpcGoto(hcFile, "client.child.v1.items[':id'].${'$'}get(", "${'$'}get", setOf(getIdTarget))
        assertRpcGoto(hcFile, "client.child.v1.items[':id'].${'$'}get(", ":id", setOf(getIdTarget))
        assertRpcGoto(hcFile, "byId.${'$'}get(", "${'$'}get", setOf(getIdTarget))
        assertRpcGoto(hcFile, "mirror[':id'].${'$'}put(", "${'$'}put", setOf(putIdTarget))
        assertRpcGoto(hcFile, "mirror[':id'].${'$'}patch(", "${'$'}patch", setOf(patchIdTarget))
        assertRpcGoto(hcFile, "mirror[':id'].${'$'}delete(", "${'$'}delete", setOf(deleteIdTarget))
        assertRpcGoto(hcFile, "const { ${'$'}post: createMirror } = mirror", "${'$'}post", setOf(postRootTarget))
        assertRpcGoto(hcFile, "mirror.${'$'}options()", "${'$'}options", setOf(optionsRootTarget))
        assertRpcGoto(hcFile, "mirror[':id'].${'$'}path(", "${'$'}path", allIdTargets)
        assertRpcGoto(hcFile, "mirror[':id'].${'$'}url(", "${'$'}url", allIdTargets)
        assertRpcGoto(hcFile, "typeof smokeHc['hono-smoke']['items']['${'$'}post']", "${'$'}post", setOf(smokeItemsTarget))
        assertRpcGoto(hcFile, "SmokeHcClient['hono-smoke']['esm']['${'$'}get']", "${'$'}get", setOf(esmTarget))
        assertRpcGoto(hcFile, "typeof smokeHc.mirror.${'$'}post", "${'$'}post", setOf(postRootTarget))
        assertRpcGoto(hcFile, "SmokeHcClient['mirror'][':id']['${'$'}get']", "${'$'}get", setOf(getIdTarget))
        assertEmpty(rpcGoto(hcFile, "  ].esm.${'$'}get()", "${'$'}get"))
        assertFalse(rpcGoto(hcFile, "const { ':id': byId } = mirror", "mirror").any { it.containingFile == itemsFile })

        // proxy-client.ts (backed by pure types/app-client.d.ts)
        assertRpcGoto(proxyFile, "api['hono-smoke'].esm.${'$'}get()", "${'$'}get", setOf(esmTarget))
        assertRpcGoto(proxyFile, "api.child.v1.health.${'$'}get()", "${'$'}get", setOf(healthTarget))
        assertRpcGoto(proxyFile, "api.mirror[':id'].${'$'}get(", "${'$'}get", setOf(getIdTarget))
        assertRpcGoto(proxyFile, "api.mirror.${'$'}post(", "${'$'}post", setOf(postRootTarget))
        assertRpcGoto(proxyFile, "mirror.${'$'}options()", "${'$'}options", setOf(optionsRootTarget))
        assertRpcGoto(proxyFile, "castApi.child.v1.items[':id'].${'$'}delete(", "${'$'}delete", setOf(deleteIdTarget))
        assertRpcGoto(proxyFile, "api.mirror[':id'].${'$'}path(", "${'$'}path", allIdTargets)
        assertRpcGoto(proxyFile, "typeof proxyApi.mirror.${'$'}post", "${'$'}post", setOf(postRootTarget))
        assertRpcGoto(proxyFile, "AppClient['mirror'][':id']['${'$'}get']", "${'$'}get", setOf(getIdTarget))

        // testing-client.ts
        assertRpcGoto(testingFile, "appTestClient['hono-smoke'].esm.${'$'}get()", "${'$'}get", setOf(esmTarget))
        assertRpcGoto(testingFile, "appTestClient.mirror[':id'].${'$'}get(", "${'$'}get", setOf(getIdTarget))
        assertRpcGoto(testingFile, "itemsTestClient.index.${'$'}post(", "${'$'}post", setOf(postRootTarget))
        assertRpcGoto(testingFile, "itemsTestClient[':id'].${'$'}get(", "${'$'}get", setOf(getIdTarget))
        assertUrlGoto(testingFile, "app.request('/hono-smoke/esm')", "esm", setOf(esmTarget))
        assertUrlGoto(testingFile, "app.request('http://localhost:3000/child/v1/items/42')", "42", setOf(getIdTarget))
        assertUrlGoto(testingFile, "app.request(`/mirror/", "mirror", setOf(getIdTarget), checkAtEnd = false)
        assertUrlGoto(testingFile, "app.request('/mirror', {", "mirror", setOf(postRootTarget))
        assertUrlGoto(testingFile, "items.request('/42')", "42", setOf(getIdTarget))
        val fakeOffset = testingFile.text.indexOf("esm", offset(testingFile, "fakeClient.request('/hono-smoke/esm')"))
        assertFalse(testingFile.findReferenceAt(fakeOffset) is UrlPathReference)

        fun usageLinesByFile(target: PsiElement): Map<String, Set<String>> {
            val all = myFixture.findUsages(target).filter { it.virtualFile != null }
            val coords = all.map { it.virtualFile!!.path to it.navigationOffset }
            assertEquals("Expected deduplicated usages: $all", coords.size, coords.toSet().size)
            val root = myFixture.findFileInTempDir("")!!.path
            return all.groupBy { it.virtualFile!!.path.removePrefix("$root/") }.mapValues { (_, items) ->
                items.map { usage ->
                    val doc = FileDocumentManager.getInstance().getDocument(usage.virtualFile!!)!!
                    doc.text.lines()[doc.getLineNumber(usage.navigationOffset)].trim()
                }.toSet()
            }
        }

        // Dynamic Endpoints tool window Find Usages for GET /mirror/:id
        val mirrorGetEndpoint = group("routes/items.mjs").endpoints.single { it.method == "GET" && it.path == "/mirror/:id" }
        val mirrorGetSearchable = UrlPathReference.createSearchableElement(project, HonoUrlTargetInfo(mirrorGetEndpoint))!!
        val mirrorGetUsages = usageLinesByFile(mirrorGetSearchable)
        assertNull("Self-hit on routes/items.mjs: ${mirrorGetUsages["routes/items.mjs"]}", mirrorGetUsages["routes/items.mjs"])
        assertEquals(setOf("GET http://localhost:3000/mirror/42"), mirrorGetUsages["requests.http"])
        assertEquals(
            setOf("return fetch('/mirror/42')", "return fetch(`/mirror/${'$'}{id}`)"),
            mirrorGetUsages["clients/fetch-client.ts"],
        )
        assertEquals(
            setOf(
                "export type GetMirrorResponse = InferResponseType<SmokeHcClient['mirror'][':id']['${'$'}get']>",
                "const mirrorItem = await byId.${'$'}get({ param: { id: '42' } })",
                "const mirrorPath = mirror[':id'].${'$'}path({ param: { id: '42' } })",
                "const mirrorUrl = mirror[':id'].${'$'}url({ param: { id: '42' } })",
            ),
            mirrorGetUsages["clients/hc-client.ts"],
        )
        assertEquals(
            setOf(
                "export type ProxyGetMirrorResponse = InferResponseType<AppClient['mirror'][':id']['${'$'}get']>",
                "const item = await api.mirror[':id'].${'$'}get({ param: { id: '42' } })",
                "const itemPath = api.mirror[':id'].${'$'}path({ param: { id: '42' } })",
            ),
            mirrorGetUsages["clients/proxy-client.ts"],
        )
        assertEquals(
            setOf(
                "const rpcMirror = await appTestClient.mirror[':id'].${'$'}get({ param: { id } })",
                "const rpcItemsGet = await itemsTestClient[':id'].${'$'}get({ param: { id } })",
                "const reqMirrorTemplate = await app.request(`/mirror/${'$'}{id}`)",
                "const reqSubRouter = await items.request('/42')",
            ),
            mirrorGetUsages["clients/testing-client.ts"],
        )
        assertEquals(
            setOf("const response = await app.request('/mirror/42', { method: 'HEAD' })"),
            mirrorGetUsages["runtime.test.mjs"],
        )

        // Gutter Find Usages for GET /hono-smoke/esm excludes callShadowedHc and fakeClient.request
        val esmTargetInfo = honoUsageTarget(project, "/hono-smoke/esm", setOf("GET"))!!
        val esmUsages = usageLinesByFile(esmTargetInfo)
        assertEquals(setOf("return fetch('/hono-smoke/esm')"), esmUsages["clients/fetch-client.ts"])
        assertEquals(
            setOf(
                "export type GetEsmResponse = InferResponseType<SmokeHcClient['hono-smoke']['esm']['${'$'}get']>",
                "const esm = await client['hono-smoke'].esm.${'$'}get()",
            ),
            esmUsages["clients/hc-client.ts"],
        )
        assertEquals(setOf("const esm = await api['hono-smoke'].esm.${'$'}get()"), esmUsages["clients/proxy-client.ts"])
        assertEquals(
            setOf(
                "const rpcEsm = await appTestClient['hono-smoke'].esm.${'$'}get()",
                "const reqEsm = await app.request('/hono-smoke/esm')",
            ),
            esmUsages["clients/testing-client.ts"],
        )

        // Gutter Find Usages for POST /mirror matches mounted root testClient(items).index.$post and proxy/hc/app.request
        val mirrorPostUsages = usageLinesByFile(honoUsageTarget(project, "/mirror", setOf("POST"))!!)
        val fetchMirrorPost = mirrorPostUsages["clients/fetch-client.ts"].orEmpty()
        assertTrue(
            fetchMirrorPost.toString(),
            fetchMirrorPost.containsAll(listOf("return fetch('/mirror', {", "return fetch('/mirror', { method: 'OPTIONS' })")),
        )
        assertTrue(fetchMirrorPost.toString(), fetchMirrorPost.all { it.contains("'/mirror") || it.contains("`/mirror") })
        assertEquals(
            setOf(
                "export type CreateMirrorRequest = InferRequestType<typeof smokeHc.mirror.${'$'}post>",
                "const { ${'$'}post: createMirror } = mirror",
            ),
            mirrorPostUsages["clients/hc-client.ts"],
        )
        assertEquals(
            setOf(
                "export type ProxyCreateMirrorRequest = InferRequestType<typeof proxyApi.mirror.${'$'}post>",
                "const created = await api.mirror.${'$'}post({ json: { name: 'notebook' } })",
            ),
            mirrorPostUsages["clients/proxy-client.ts"],
        )
        assertEquals(
            setOf(
                "const rpcItemsCreate = await itemsTestClient.index.${'$'}post({ json: { name: 'notebook' } })",
                // Native static UrlPathReference search also matches the leading `/mirror` segment of `/mirror/${'$'}{id}`.
                "const reqMirrorTemplate = await app.request(`/mirror/${'$'}{id}`)",
                "const reqMirrorPost = await app.request('/mirror', {",
            ),
            mirrorPostUsages["clients/testing-client.ts"],
        )
    }
}
