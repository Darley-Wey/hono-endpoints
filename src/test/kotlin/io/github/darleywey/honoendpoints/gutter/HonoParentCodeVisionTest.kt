package io.github.darleywey.honoendpoints.gutter

import com.intellij.DynamicBundle
import com.intellij.codeInsight.codeVision.CodeVisionAnchorKind
import com.intellij.codeInsight.codeVision.CodeVisionHost
import com.intellij.codeInsight.codeVision.settings.CodeVisionSettings
import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.codeInsight.codeVision.ui.model.CodeVisionListData
import com.intellij.codeInsight.hints.codeVision.DaemonBoundCodeVisionProvider
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.DumbModeTestUtils
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.utils.codeVision.CodeVisionTestCase
import java.util.Locale

class HonoParentCodeVisionTest : CodeVisionTestCase() {
    fun testEditorRendersParentHintsAboveTheRouterAndTheActualPathLines() {
        val settings = CodeVisionSettings.getInstance()
        val defaultPosition = settings.defaultPosition
        Disposer.register(testRootDisposable) { settings.defaultPosition = defaultPosition }
        settings.defaultPosition = CodeVisionAnchorKind.Right
        val file = myFixture.addFileToProject("routes.js", """
            const { Hono } = require('hono')
            const child = new Hono()
            child.get(
                '/detail', handler
            ).post('/save', handler)
            new Hono().route('/v1', child)
        """.trimIndent())
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        project.putUserData(CodeVisionHost.isCodeVisionTestKey, true)
        myFixture.doHighlighting()
        val editor = myFixture.editor
        waitForCodeVisionSync(editor, project.service<CodeVisionHost>(), testRootDisposable)
        val hintLines = editor.inlayModel.getBlockElementsInRange(0, file.textLength).flatMap { block ->
            block.getUserData(CodeVisionListData.KEY)?.visibleLens.orEmpty().filter { it.providerId == "hono.parent.context" }.map {
                assertTrue(block.properties.isShownAbove)
                editor.document.getLineNumber(block.offset) to (it as ClickableTextCodeVisionEntry).text
            }
        }
        assertEquals(listOf(1 to "/v1", 3 to "/v1/detail", 4 to "/v1/save", 5 to "/v1"), hintLines.sortedBy { it.first })
    }

    fun testSameLineDeclarationAndPathShareAHintAndOnlyExistingRegistrationsNavigate() {
        val file = myFixture.addFileToProject("registrations.js", """
            const { Hono } = require('hono')
            const child = new Hono().get('/first', handler)
            const app = new Hono().route('/early', child)
            child.post('/second', handler)
            app.route('/late', child)
            child.get('/unmounted', handler)
            child.get(dynamic, handler)
            new Map().get('/foreign')
        """.trimIndent())
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val editor = myFixture.editor
        val hints = HonoParentCodeVisionProvider().computeForEditor(editor, file)
        val byAnchor = hints.associate { (range, entry) -> range.substring(file.text) to entry as ClickableTextCodeVisionEntry }
        assertEquals(setOf("'/early'", "'/first'", "'/second'", "'/late'"), byAnchor.keys)
        val first = byAnchor.getValue("'/first'")
        val second = byAnchor.getValue("'/second'")
        assertEquals("▾ /.../first", first.text)
        assertEquals("/late/second", second.text)
        second.onClick(editor)
        PlatformTestUtil.waitWithEventsDispatching("Expected the mount after POST /second", {
            editor.caretModel.offset == file.text.indexOf("'/late'")
        }, 10)
    }

    fun testMountedDeclarationGetsOneLensAndClickResolvesCurrentParents() {
        val child = myFixture.addFileToProject("lib/child.mts", """
            import { Hono as App } from 'hono'
            export const child =
                new App().basePath('/api').get('/info', handler)
            const unmounted = new App()
        """.trimIndent())
        val parent = myFixture.addFileToProject("main.mts", """
            import { Hono } from 'hono'
            import { child as sub } from './lib/child.mjs'
            const app = new Hono().route('/old', sub).route('/v2', sub)
        """.trimIndent())
        myFixture.configureFromExistingVirtualFile(child.virtualFile)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val provider = DaemonBoundCodeVisionProvider.extensionPoint.extensionList.filterIsInstance<HonoParentCodeVisionProvider>().single()
        val editor = myFixture.editor
        val hints = provider.computeForEditor(editor, child)
        fun hintTexts() = provider.computeForEditor(editor, child).associate { (range, entry) ->
            range.substring(child.text) to (entry as ClickableTextCodeVisionEntry).text
        }
        assertEquals(mapOf("child" to "▾ /.../", "'/api'" to "▾ /.../api", "'/info'" to "/.../api/info", "unmounted" to "/"), hintTexts())
        val info = hints.single { it.first.substring(child.text) == "'/info'" }.second as ClickableTextCodeVisionEntry
        info.onClick(editor)
        PlatformTestUtil.waitWithEventsDispatching("Both URLs should jump directly to the same basePath", {
            editor.caretModel.offset == child.text.indexOf("'/api'")
        }, 10)
        val hint = hints.single { it.first.substring(child.text) == "child" }.second as ClickableTextCodeVisionEntry
        assertSame(ParentContextIcons.inlay, hint.icon)

        val documents = PsiDocumentManager.getInstance(project)
        val doc = documents.getDocument(parent)!!
        WriteCommandAction.runWriteCommandAction(project) { doc.setText(doc.text.substringBefore(".route('/old'") + ".route('/new', sub)") }
        documents.commitAllDocuments()
        assertEquals(mapOf("child" to "/new", "'/api'" to "/new/api", "'/info'" to "/new/api/info", "unmounted" to "/"), hintTexts())
        // Even a click on the old two-target lens must follow the remaining mount.
        hint.onClick(editor)
        PlatformTestUtil.waitWithEventsDispatching("Expected navigation to the replacement mount", {
            FileEditorManager.getInstance(project).selectedTextEditor?.let {
                it.document == doc && it.caretModel.offset == doc.text.indexOf("'/new'")
            } == true
        }, 10)
        DumbModeTestUtils.runInDumbModeSynchronously(project) { assertEmpty(provider.computeForEditor(editor, child)) }
        WriteCommandAction.runWriteCommandAction(project) { parent.delete() }
        assertEquals(mapOf("child" to "/", "'/api'" to "/api", "'/info'" to "/api/info", "unmounted" to "/"), hintTexts())
    }

    fun testEnglishAndSimplifiedChineseResources() {
        val loader = HonoParentCodeVisionProvider::class.java.classLoader
        val english = DynamicBundle.getResourceBundle(loader, "messages.HonoBundle", Locale.ENGLISH)
        val chinese = DynamicBundle.getResourceBundle(loader, "messages.HonoBundle", Locale.SIMPLIFIED_CHINESE)
        assertEquals(english.keySet(), chinese.keySet())
        assertEquals("Choose Navigation Context", english.getString("navigation.parent.chooser"))
        assertEquals("选择导航上下文", chinese.getString("navigation.parent.chooser"))
        assertEquals("转到父上下文", chinese.getString("navigation.parent"))
        assertEquals("This is a top level context", english.getString("navigation.parent.top.level"))
        assertEquals("这是顶层上下文", chinese.getString("navigation.parent.top.level"))
        assertEquals("显示 {0} 的所有端点", chinese.getString("navigation.show.endpoints"))
        assertEquals("在 HTTP 客户端中生成请求: {0}", chinese.getString("navigation.http.request"))
        assertEquals("将 {0} 复制到剪贴板", chinese.getString("navigation.copy.path"))
    }
}
