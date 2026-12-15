package io.github.darleywey.honoendpoints.analysis

import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.indexing.FileBasedIndex

class HonoRouteIndexTest : BasePlatformTestCase() {
    fun testSkipsUnrelatedFilesDeclarationsTestsTypeExportsAndLocalsInExports() {
        val plain = myFixture.addFileToProject("src/plain.ts", "export const answer = 42")
        val sideEffect = myFixture.addFileToProject("src/sideEffect.ts", """
            import './polyfill'
            console.log('ready')
        """.trimIndent())
        val react = myFixture.addFileToProject("src/Button.tsx", """
            import { useState } from 'react'
            const cache = new Map<string, string>()
            export const Button = () => {
                cache.get('/not-hono')
                return useState(0)
            }
        """.trimIndent())
        val wrappedClient = myFixture.addFileToProject("src/http.ts", """
            import axios from 'axios'
            const client = axios.create()
            export const load = () => client.get('/not-hono')
        """.trimIndent())
        val localInExport = myFixture.addFileToProject("src/Page.tsx", """
            import { helper } from './helper'
            import axios from 'axios'
            export function Page() {
                const local = helper
                const client = axios
                return [local, client]
            }
            export const arrow = (arg = helper) => {
                const inner = arg
                return inner
            }
        """.trimIndent())
        val typeOnly = myFixture.addFileToProject("src/types.ts", """
            import type { Hono } from 'hono'
            export type App = Hono
        """.trimIndent())
        val typeExports = myFixture.addFileToProject("src/typeExports.ts", """
            export type { Foo } from './foo'
            export { type Bar, type Baz as Qux } from './bar'
        """.trimIndent())
        val valueNamedType = myFixture.addFileToProject("src/valueNamedType.ts", """
            export { type } from './typeHolder'
        """.trimIndent())
        val declaration = myFixture.addFileToProject("src/api.d.ts", """
            import { Hono } from 'hono'
            export declare const app: Hono
        """.trimIndent())
        val unitTest = myFixture.addFileToProject("src/app.test.ts", """
            import { Hono } from 'hono'
            new Hono().get('/test-only', () => {})
        """.trimIndent())
        val dependencyJs = myFixture.addFileToProject("node_modules/pkg/index.js", """
            import { Hono } from 'hono'
            new Hono().get('/dep', () => {})
        """.trimIndent())
        val namespaceImport = myFixture.addFileToProject("src/namespaceImport.ts", """
            import * as ns from './ns'
            ns.get('/ns', () => {})
        """.trimIndent())
        val cjsExternal = myFixture.addFileToProject("src/cjsExternal.cjs", """
            const axios = require('axios')
            axios.get('/ext', () => {})
        """.trimIndent())
        val honoReexport = myFixture.addFileToProject("src/honoReexport.ts", """
            export { default as cors } from 'hono/cors'
            export { Hono } from 'hono'
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        val index = FileBasedIndex.getInstance()
        val skipped = listOf(
            plain, sideEffect, react, wrappedClient, localInExport, typeOnly, typeExports,
            declaration, unitTest, dependencyJs, namespaceImport, cjsExternal, honoReexport,
        )
        for (file in skipped) {
            assertEmpty(
                "Expected no Hono index entries for ${file.virtualFile.path}",
                index.getFileData(HonoRouteIndex.NAME, file.virtualFile, project).keys,
            )
        }
        assertEquals(
            setOf(HonoRouteIndex.namedKey("type")),
            index.getFileData(HonoRouteIndex.NAME, valueNamedType.virtualFile, project).keys,
        )
    }

    fun testFollowsDirectReexportedDefaultAndIndexRoutersWithoutSelectingUnrelatedConsumers() {
        myFixture.addFileToProject("package.json", """
            {
              "name": "index-test",
              "imports": {
                "#pkg-entry": {
                  "import": "./src/server.ts",
                  "default": "./src/server.ts"
                }
              }
            }
        """.trimIndent())
        myFixture.addFileToProject("tsconfig.json", """
            {
              "compilerOptions": {
                "baseUrl": ".",
                "module": "ESNext",
                "moduleResolution": "Bundler",
                "paths": {
                  "@/*": ["./src/*"],
                  "#entry": ["./src/server.ts"]
                }
              }
            }
        """.trimIndent())
        myFixture.addFileToProject("packages/api/tsconfig.json", """{"compilerOptions":{}}""")
        myFixture.addFileToProject("packages/api/src/router.ts", """
            import { Hono } from 'hono'
            export default new Hono()
        """.trimIndent())
        myFixture.addFileToProject("apps/web/tsconfig.json", """
            {
              "compilerOptions": {
                "paths": {
                  "#cross": ["../../packages/api/src/router.ts"]
                }
              }
            }
        """.trimIndent())
        myFixture.addFileToProject("node_modules/axios/index.d.ts", """
            declare const axios: { get(url: string): Promise<void> }
            export default axios
        """.trimIndent())
        myFixture.addFileToProject("src/base.ts", """
            import { Hono } from 'hono'
            export const app = new Hono()
        """.trimIndent())
        myFixture.addFileToProject("src/barrel.ts", "export * from './base'")
        myFixture.addFileToProject("src/renamed.ts", "export { app as api } from './barrel'")
        myFixture.addFileToProject("src/namedRoutes.ts", """
            import { api } from './renamed'
            api.get('/named', handler)
        """.trimIndent())
        myFixture.addFileToProject("src/defaultBase.ts", """
            import { Hono } from 'hono'
            export default new Hono()
        """.trimIndent())
        myFixture.addFileToProject("src/defaultRoutes.ts", """
            import root from './defaultBase.js'
            root.post('/default', handler)
        """.trimIndent())
        myFixture.addFileToProject("src/defaultNamedImport.ts", """
            import { default as root } from './defaultBase'
            root.get('/default-named', handler)
        """.trimIndent())
        myFixture.addFileToProject("src/localDefault.ts", """
            import { Hono } from 'hono'
            const app = new Hono()
            export { app as default }
        """.trimIndent())
        myFixture.addFileToProject("src/localDefaultRoutes.ts", """
            import root from './localDefault'
            root.get('/local-default', handler)
        """.trimIndent())
        myFixture.addFileToProject("src/cjsBase.cjs", """
            const { Hono } = require('hono')
            module.exports = new Hono()
        """.trimIndent())
        myFixture.addFileToProject("src/cjsRoutes.cjs", """
            const root = require('./cjsBase.cjs')
            root.delete('/cjs', handler)
        """.trimIndent())
        myFixture.addFileToProject("src/reexportDefault.ts", """
            export { default as reDefault } from './defaultBase'
        """.trimIndent())
        myFixture.addFileToProject("src/reexportDefaultRoutes.ts", """
            import { reDefault } from './reexportDefault'
            reDefault.patch('/re-default', handler)
        """.trimIndent())
        myFixture.addFileToProject("src/indexDir/index.ts", """
            import { Hono } from 'hono'
            export default new Hono()
        """.trimIndent())
        myFixture.addFileToProject("src/indexDir/more.ts", """
            import root from './'
            root.get('/index-dot', handler)
        """.trimIndent())
        myFixture.addFileToProject("src/indexDirRoutes.ts", """
            import root from './indexDir'
            root.put('/index-dir', handler)
        """.trimIndent())
        myFixture.addFileToProject("src/aliasIndexDirRoutes.ts", """
            import root from '@/indexDir'
            root.get('/alias-index-dir', handler)
        """.trimIndent())
        myFixture.addFileToProject("src/aliasIndexExplicitRoutes.ts", """
            import root from '@/indexDir/index'
            root.get('/alias-index-explicit', handler)
        """.trimIndent())
        myFixture.addFileToProject("src/server.ts", """
            import { Hono } from 'hono'
            export default new Hono()
        """.trimIndent())
        myFixture.addFileToProject("src/aliasReexport.ts", """
            export { default } from '@/server'
        """.trimIndent())
        myFixture.addFileToProject("src/aliasReexportRoutes.ts", """
            import root from '@/aliasReexport'
            root.get('/alias-reexport', handler)
        """.trimIndent())
        myFixture.addFileToProject("src/wildcardAliasRoutes.ts", """
            import root from '@/server'
            root.get('/wildcard-alias', handler)
        """.trimIndent())
        myFixture.addFileToProject("src/exactAliasRoutes.ts", """
            import root from '#entry'
            root.get('/exact-alias', handler)
        """.trimIndent())
        myFixture.addFileToProject("src/pkgImportRoutes.ts", """
            import root from '#pkg-entry'
            root.get('/pkg-import', handler)
        """.trimIndent())
        myFixture.addFileToProject("apps/web/src/crossRoutes.ts", """
            import root from '#cross'
            root.get('/cross-tsconfig', handler)
        """.trimIndent())
        val axiosCaller = myFixture.addFileToProject("src/axiosCaller.ts", """
            import axios from 'axios'
            export function fetchUsers() { return axios.get('/external') }
        """.trimIndent())
        val uiBarrel = myFixture.addFileToProject("src/uiBarrel.ts", """
            export { default as Button } from '@mui/material/Button'
            export { default as Dialog } from '@mui/material/Dialog'
        """.trimIndent())
        val unrelatedCaller = myFixture.addFileToProject("src/unrelatedCaller.ts", """
            import { request } from './request'
            export function load() { return request.get('/external') }
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        val allKeys = FileBasedIndex.getInstance().getAllKeys(HonoRouteIndex.NAME, project)
        assertTrue(allKeys.none { "mui" in it || "axios" in it || "#entry" in it })

        val selected = HonoProjectScanner.indexedCallOffsets(project).keys
        assertFalse(axiosCaller.virtualFile in selected)
        assertFalse(uiBarrel.virtualFile in selected)
        assertFalse(unrelatedCaller.virtualFile in selected)

        val routes = HonoProjectScanner.scanProject(project)
            .flatMap { it.endpoints }
            .map { "${it.method} ${it.path}" }
            .toSet()
        assertEquals(
            setOf(
                "GET /named",
                "POST /default",
                "GET /default-named",
                "GET /local-default",
                "DELETE /cjs",
                "PATCH /re-default",
                "GET /index-dot",
                "PUT /index-dir",
                "GET /alias-index-dir",
                "GET /alias-index-explicit",
                "GET /alias-reexport",
                "GET /wildcard-alias",
                "GET /exact-alias",
                "GET /pkg-import",
                "GET /cross-tsconfig",
            ),
            routes,
        )
    }

    fun testHandlesCyclicLocalAliasesDuringIndexing() {
        val diamondAboveCycle = buildString {
            appendLine("let x = y")
            appendLine("let y = x")
            appendLine("let d0 = x")
            for (i in 1..24) {
                appendLine("let d$i = d${i - 1}")
                appendLine("d$i = d${i - 1}")
            }
            appendLine("d24.get('/dead-cycle', handler)")
        }
        val file = myFixture.addFileToProject("src/cycle.ts", """
            import { Hono } from 'hono'
            let a = b
            let b = a
            const app = new Hono()
            a = app
            b.get('/cycle', handler)
            app.get('/real', handler)
            $diamondAboveCycle
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        val entries = FileBasedIndex.getInstance().getFileData(HonoRouteIndex.NAME, file.virtualFile, project)
        val offsets = entries[HonoRouteIndex.DIRECT_KEY]?.callOffsets.orEmpty()
        assertTrue(file.text.indexOf("get('/cycle'") in offsets)
        assertTrue(file.text.indexOf("get('/real'") in offsets)
        assertFalse(file.text.indexOf("get('/dead-cycle'") in offsets)
        assertEquals(
            listOf("GET /real"),
            HonoProjectScanner.scanProject(project).single().endpoints.map { "${it.method} ${it.path}" },
        )
    }
}
