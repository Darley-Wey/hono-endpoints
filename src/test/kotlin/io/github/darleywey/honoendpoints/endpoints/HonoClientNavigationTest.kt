package io.github.darleywey.honoendpoints.endpoints

import com.intellij.codeInsight.navigation.actions.GotoDeclarationAction
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.microservices.url.UrlPath
import com.intellij.microservices.url.UrlResolveRequest
import com.intellij.microservices.url.references.UrlPathReference
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.darleywey.honoendpoints.analysis.HonoClientResolver
import io.github.darleywey.honoendpoints.analysis.HonoClientTarget
import io.github.darleywey.honoendpoints.analysis.HonoDeclarationSourceResolver
import io.github.darleywey.honoendpoints.analysis.HonoPackageResolver
import io.github.darleywey.honoendpoints.gutter.honoUsageTarget
import io.github.darleywey.honoendpoints.project.HonoProjectModel

class HonoClientNavigationTest : BasePlatformTestCase() {
    fun testUrlResolverMatchesStaticDynamicConstrainedAndWildcardRoutesByMethod() {
        val file = myFixture.addFileToProject("src/app.ts", """
            import { Hono } from 'hono'
            export const app = new Hono()
                .get('/users', listUsers)
                .post('/users', createUser)
                .get('/users/:id{[0-9]+}', getUser)
                .get('/docs/:slug?', getDoc)
                .get('/files/*', getFile)
                .get('/redos/:x{(.*a){25}b}', redos)
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val resolver = HonoUrlResolverFactory().forProject(project)

        fun resolve(path: String, method: String?, scheme: String? = "http://"): Set<Int> =
            resolver.resolve(UrlResolveRequest(scheme, "localhost:8787", UrlPath.fromExactString(path), method))
                .mapNotNull { it.resolveToPsiElement()?.textOffset }.toSet()

        assertEquals(setOf(file.text.indexOf("'/users'")), resolve("/users", "GET"))
        assertEquals(setOf(file.text.lastIndexOf("'/users'")), resolve("/users", "POST"))
        assertEquals(setOf(file.text.indexOf("'/users'"), file.text.lastIndexOf("'/users'")), resolve("/users", null))
        assertEquals(resolve("/users", "GET"), resolve("/users", "HEAD"))
        assertEmpty(resolve("/users", "DELETE"))
        assertEmpty(resolve("/users", "GET", scheme = "ws://"))

        assertEquals(setOf(file.text.indexOf("'/users/:id{[0-9]+}'")), resolve("/users/42", "GET"))
        assertEmpty(resolve("/users/abc", "GET"))
        assertEquals(setOf(file.text.indexOf("'/docs/:slug?'")), resolve("/docs", "GET"))
        assertEquals(setOf(file.text.indexOf("'/docs/:slug?'")), resolve("/docs/intro", "GET"))
        assertEquals(setOf(file.text.indexOf("'/files/*'")), resolve("/files/a/b/c", "GET"))
        val redosStart = System.nanoTime()
        assertEmpty(resolve("/redos/" + "a".repeat(30) + "c", "GET"))
        val redosElapsedMs = (System.nanoTime() - redosStart) / 1_000_000
        assertTrue("Expected bounded regex matching, took ${redosElapsedMs}ms", redosElapsedMs < 2_000)

        val templatePath = UrlPath(
            listOf(
                UrlPath.PathSegment.Exact(""),
                UrlPath.PathSegment.Exact("docs"),
                UrlPath.PathSegment.Undefined,
            ),
        )
        val templateMatches = resolver.resolve(UrlResolveRequest("http://", "localhost:8787", templatePath, "GET"))
            .map { it.path.segments.size to it.resolveToPsiElement()?.textOffset }.toSet()
        assertEquals(setOf(3 to file.text.indexOf("'/docs/:slug?'")), templateMatches)

        val variantPaths = resolver.getVariants().map { it.path.getPresentation() }.toSet()
        assertEquals(setOf("/users", "/users/*", "/docs", "/docs/*", "/files/\${..}", "/redos/*"), variantPaths)
    }

    fun testDirectRequestsDoNotCrossOverlappingMounts() {
        val file = myFixture.addFileToProject("src/overlap.ts", """
            import { Hono } from 'hono'
            const child = new Hono().get('/foo', read)
            const app = new Hono().route('/a', child).route('/a/b', child)
            child.request('/b/foo')
            child.request('/foo')
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        assertUrlResolvesToAny(file, "child.request('/b/foo')", "foo", emptySet())
        assertUrlResolvesTo(file, "child.request('/foo')", "foo", file, "'/foo'")
    }

    fun testDirectRequestsSeeLateRoutesAndRespectSpreadOrder() {
        val file = myFixture.addFileToProject("src/late.ts", """
            import { Hono } from 'hono'
            const app = new Hono()
            const child = new Hono().get('/early', early)
            app.route('/api', child)
            child.get('/late', read)
            child.post('/late', write)
            const opts = { method: 'POST' }
            child.request('/late', { method: 'GET', ...opts })
            child.request('/late', { ...opts, method: 'GET' })
            app.request('/api/late')
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val get = file.virtualFile.path to file.text.indexOf("'/late'")
        val post = file.virtualFile.path to file.text.indexOf("'/late'", get.second + 1)
        assertUrlResolvesToAny(file, "child.request('/late', { method", "late", setOf(get, post))
        assertUrlResolvesToAny(file, "child.request('/late', { ...opts", "late", setOf(get))
        assertUrlResolvesToAny(file, "app.request('/api/late')", "late", emptySet())
    }

    fun testAppRequestSupportsMountedRoutersTemplatesMethodsAndIgnoresNonHono() {
        val items = myFixture.addFileToProject("src/items.ts", """
            import { Hono } from 'hono'
            export const items = new Hono()
                .get('/:id', getItem)
                .post('/', createItem)
        """.trimIndent())
        val app = myFixture.addFileToProject("src/app.ts", """
            import { Hono } from 'hono'
            import { items } from './items.js'
            export const app = new Hono()
                .route('/mirror', items)
                .get('/health', health)
            export const second = new Hono().get('/health', otherHealth).get('/private', other)
        """.trimIndent())
        val testFile = myFixture.addFileToProject("src/app.test.ts", """
            import { app } from './app.js'
            import { items } from './items.js'
            const id = '42'
            const opts = { method: 'POST' }
            const other = { request: (u: string) => u }
            async function run() {
                await app.request('/health')
                await app.request('http://localhost/private')
                await app.request('http://localhost/mirror', { method: 'POST' })
                await app.request('/mirror', { ...opts })
                await app.request(`/mirror/${'$'}{id}`)
                await items.request('/99')
                await items.request('/77', { method: 'HEAD' })
                await items.request('http://localhost/88')
                await items.request('http://localhost?a=1/2')
                await app.request(`${'$'}{id}`)
                await app.request(`${'$'}{id}?foo=${'$'}{id}&bar=1`)
                other.request('/health')
            }
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        assertUrlResolvesToAny(testFile, "app.request('http://localhost/private", "private", emptySet())
        assertUrlResolvesTo(testFile, "app.request('/health')", "health", app, "'/health'")
        assertUrlResolvesTo(testFile, "app.request('http://localhost/mirror'", "mirror", items, "'/'")
        assertUrlResolvesTo(testFile, "app.request('/mirror', { ...opts })", "mirror", items, "'/'")
        assertUrlResolvesTo(testFile, "app.request(`/mirror/", "mirror", items, "'/:id'", checkAtEnd = false)
        assertUrlResolvesTo(testFile, "items.request('/99')", "99", items, "'/:id'")
        assertUrlResolvesTo(testFile, "items.request('/77', { method: 'HEAD' })", "77", items, "'/:id'")
        assertUrlResolvesTo(testFile, "items.request('http://localhost/88')", "88", items, "'/:id'")
        val querySlashOffset = testFile.text.indexOf("/2", testFile.text.indexOf("items.request('http://localhost?a=1/2')"))
        assertFalse(testFile.findReferenceAt(querySlashOffset) is UrlPathReference)

        val dynamicOffset = testFile.text.indexOf("${'$'}{id}", testFile.text.indexOf("app.request(`${'$'}{id}`)"))
        assertFalse(testFile.findReferenceAt(dynamicOffset) is UrlPathReference)
        val queryOnlyOffset = testFile.text.indexOf("bar=1", testFile.text.indexOf("app.request(`${'$'}{id}?foo="))
        assertFalse(testFile.findReferenceAt(queryOnlyOffset) is UrlPathReference)

        val otherRefs = testFile.findReferenceAt(testFile.text.indexOf("other.request('/health')") + "other.request('/".length)
        assertFalse(otherRefs is UrlPathReference)

        val healthUsages = findUsageLines(honoUsageTarget(project, "/health", setOf("GET"))!!, testFile)
        assertEquals(setOf("await app.request('/health')"), healthUsages)

        val idUsages = findUsageLines(honoUsageTarget(project, "/mirror/:id", setOf("GET"))!!, testFile)
        assertEquals(
            setOf(
                "await app.request(`/mirror/${'$'}{id}`)",
                "await items.request('/99')",
                "await items.request('/77', { method: 'HEAD' })",
                "await items.request('http://localhost/88')",
            ),
            idUsages,
        )
    }

    fun testEndpointsToolWindowFindUsagesMatchesDynamicClientAndHttpCallsWithoutDuplicates() {
        myFixture.addFileToProject("package.json", """{"dependencies":{"hono":"4.12.18"}}""")
        myFixture.addFileToProject("node_modules/hono/package.json", """{"name":"hono","types":"./index.d.ts"}""")
        myFixture.addFileToProject("node_modules/hono/index.d.ts", "export declare class Hono { get(path: string, handler: any): this }")
        val app = myFixture.addFileToProject("src/app.ts", """
            import { Hono } from 'hono'
            export const app = new Hono()
                .get('/users/:id{[0-9]+}', getUser)
                .get('/files/*', getFile)
            export type AppType = typeof app
        """.trimIndent())
        val http = myFixture.addFileToProject("requests.http", """
            GET http://localhost:3000/users/42

            ###
            GET http://localhost:3000/users/not-a-number

            ###
            GET http://localhost:3000/files/a/b.txt
        """.trimIndent())
        val client = myFixture.addFileToProject("src/client.ts", """
            import { hc } from 'hono/client'
            import { app, type AppType } from './app.js'
            const rpc = hc<AppType>('http://localhost:3000')
            const userId = '42'
            async function load() {
                await fetch('/users/42')
                await fetch(`/users/${'$'}{userId}`)
                await fetch('/users/not-a-number')
                await app.request('/users/7')
                await app.request('/users/8', { method: 'POST' })
                await rpc.users[':id{[0-9]+}'].${'$'}get({ param: { id: '42' } })
                await rpc.files['*'].${'$'}get()
            }
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        val endpoints = HonoProjectModel.routeGraph(project).endpoints
        val userEndpoint = endpoints.single { it.path == "/users/:id{[0-9]+}" }
        val searchable = UrlPathReference.createSearchableElement(project, HonoUrlTargetInfo(userEndpoint))!!
        val rawUsages = myFixture.findUsages(searchable).filter { it.virtualFile in setOf(http.virtualFile, client.virtualFile) }
        val offsets = rawUsages.map { it.virtualFile!!.path to it.navigationOffset }
        assertEquals("Expected deduplicated usages: $rawUsages", offsets.size, offsets.toSet().size)

        assertEquals(setOf("GET http://localhost:3000/users/42"), findUsageLines(searchable, http))
        assertEquals(
            setOf(
                "await fetch('/users/42')",
                "await fetch(`/users/${'$'}{userId}`)",
                "await app.request('/users/7')",
                "await rpc.users[':id{[0-9]+}'].${'$'}get({ param: { id: '42' } })",
            ),
            findUsageLines(searchable, client),
        )
        assertEquals(emptySet<String>(), findUsageLines(searchable, app))
    }

    fun testFetchUrlNavigatesToHonoRouteAndSuggestsCompletions() {
        myFixture.addFileToProject("package.json", """{"dependencies":{"hono":"4.12.18"}}""")
        val app = myFixture.addFileToProject("src/app.ts", """
            import { Hono } from 'hono'
            export const app = new Hono()
                .get('/hono-items', list)
                .post('/hono-items', create)
                .get('/hono-items/:id', getOne)
        """.trimIndent())
        val client = myFixture.addFileToProject("src/web.ts", """
            async function run() {
                await fetch('/hono-items')
                await fetch('/hono-items', { method: 'POST' })
                await fetch('/hono-items/123')
            }
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        assertUrlResolvesToAny(
            client, "fetch('/hono-items')", "hono-items",
            setOf(app.virtualFile.path to app.text.indexOf("'/hono-items'"), app.virtualFile.path to app.text.lastIndexOf("'/hono-items'")),
        )
        assertUrlResolvesTo(client, "fetch('/hono-items/123')", "123", app, "'/hono-items/:id'")

        myFixture.configureByText(
            "api.http",
            """
            POST http://localhost:3000/hono-items

            ###
            GET http://localhost:3000/hono-<caret>
            """.trimIndent(),
        )
        val lookups = myFixture.completeBasic()?.map { it.lookupString }.orEmpty()
        assertTrue("Expected hono-items completion, got $lookups", lookups.any { it.contains("hono-items") })
    }

    fun testHcTestClientAliasesDestructuringAndInferTypesNavigateAndFindUsages() {
        val items = myFixture.addFileToProject("src/items.ts", """
            import { Hono } from 'hono'
            export const items = new Hono()
                .get('/', listItems)
                .post('/', createItem)
                .get('/:id', getItem)
                .delete('/:id', deleteItem)
        """.trimIndent())
        val app = myFixture.addFileToProject("src/app.ts", """
            import { Hono } from 'hono'
            import { items } from './items.js'
            export const app = new Hono()
                .route('/mirror', items)
                .route('/v1/items', items)
                .get('/', home)
                .get('/hono-smoke/esm', esm)
                .get('/trailing/', trailing)
            export type AppType = typeof app
        """.trimIndent())
        val helper = myFixture.addFileToProject("src/hc.ts", """
            import { hc as createHc } from 'hono/client'
            import type { AppType } from './app.js'
            const sample = createHc<AppType>('')
            export type Client = typeof sample
            export const hcWithType = (...args: Parameters<typeof createHc>): Client => createHc<AppType>(...args)
            export const sharedClient = hcWithType('http://localhost:3000')
        """.trimIndent())
        val usage = myFixture.addFileToProject("src/usage.ts", """
            import { hc, type InferRequestType, type InferResponseType } from 'hono/client'
            import type { AppType } from './app.js'
            import { sharedClient, type Client } from './hc.js'
            const direct = hc<AppType>('http://localhost:3000')
            const mirror = sharedClient.mirror
            const { mirror: destructMirror } = sharedClient
            const { ':id': byId } = mirror
            const { ${'$'}post: createMirror } = mirror
            const { ['${'$'}post']: createMirrorComputed } = direct.mirror
            export type CreateReq = InferRequestType<typeof direct.mirror.${'$'}post>
            export type GetRes = InferResponseType<Client['mirror'][':id']['${'$'}get']>
            export async function run(paramClient: Client) {
                await direct.index.${'$'}get()
                await direct['hono-smoke'].esm.${'$'}get()
                await direct.trailing.index.${'$'}get()
                await mirror[':id'].${'$'}get({ param: { id: '1' } })
                await destructMirror[':id'].${'$'}delete({ param: { id: '1' } })
                await byId.${'$'}get({ param: { id: '2' } })
                await createMirror()
                await createMirrorComputed()
                direct.mirror[':id'].${'$'}path({ param: { id: '3' } })
                paramClient.v1.items[':id'].${'$'}get({ param: { id: '4' } })
                sharedClient.mirror['${'$'}post']()
            }
            function shadowed() {
                const hc = <T,>(u: string): any => u
                return hc<AppType>('http://localhost:3000').index.${'$'}get()
            }
        """.trimIndent())
        val testFile = myFixture.addFileToProject("src/items.test.ts", """
            import { testClient } from 'hono/testing'
            import { items } from './items.js'
            import { app } from './app.js'
            const itemsClient = testClient(items)
            const appClient = testClient(app)
            async function run() {
                await itemsClient.index.${'$'}post()
                await itemsClient[':id'].${'$'}get({ param: { id: '1' } })
                await appClient.mirror[':id'].${'$'}get({ param: { id: '2' } })
            }
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        assertGotoTargets(usage, "direct.index.${'$'}get()", "${'$'}get", app to "'/'")
        assertGotoTargets(usage, "direct['hono-smoke'].esm.${'$'}get()", "${'$'}get", app to "'/hono-smoke/esm'")
        assertGotoTargets(usage, "direct.trailing.index.${'$'}get()", "${'$'}get", app to "'/trailing/'")
        assertGotoTargets(usage, "mirror[':id'].${'$'}get(", "${'$'}get", items to "'/:id'")
        assertGotoTargets(usage, "mirror[':id'].${'$'}get(", ":id", items to "'/:id'")
        assertGotoTargets(usage, "byId.${'$'}get(", "${'$'}get", items to "'/:id'")
        assertGotoTargets(usage, "const { ${'$'}post: createMirror }", "${'$'}post", items to "'/'", lastOccurrence = true)
        assertGotoTargets(usage, "['${'$'}post']: createMirrorComputed", "${'$'}post", items to "'/'", lastOccurrence = true)
        assertGotoTargets(usage, "typeof direct.mirror.${'$'}post>", "${'$'}post", items to "'/'", lastOccurrence = true)
        assertGotoTargets(usage, "Client['mirror'][':id']['${'$'}get']>", "${'$'}get", items to "'/:id'")
        assertGotoTargets(usage, "direct.mirror[':id'].${'$'}path(", "${'$'}path", items to "'/:id'", secondTarget = items to "'/:id'", lastSecond = true)
        assertGotoTargets(usage, "paramClient.v1.items[':id'].${'$'}get(", "${'$'}get", items to "'/:id'")
        assertGotoTargets(usage, "sharedClient.mirror['${'$'}post']()", "${'$'}post", items to "'/'", lastOccurrence = true)
        assertGotoTargets(testFile, "itemsClient.index.${'$'}post()", "${'$'}post", items to "'/'", lastOccurrence = true)
        assertGotoTargets(testFile, "itemsClient[':id'].${'$'}get(", "${'$'}get", items to "'/:id'")

        // Shadowed hc must not resolve to Hono routes.
        assertEmpty(gotoTargets(usage, "return hc<AppType>('http://localhost:3000').index.${'$'}get()", "${'$'}get"))

        // Bare local variable `mirror` must remain a local declaration jump, not a route jump.
        val localTargets = gotoTargets(usage, "await mirror[':id'].${'$'}get(", "mirror")
        assertFalse(localTargets.any { it.containingFile == items })

        // Find Usages on GET /mirror/:id includes mirror $get, $path, InferResponseType, testClient(items), testClient(app),
        // and excludes /v1/items/:id and DELETE.
        val mirrorGetTarget = honoUsageTarget(project, "/mirror/:id", setOf("GET"))!!
        assertEquals(
            setOf(
                "export type GetRes = InferResponseType<Client['mirror'][':id']['${'$'}get']>",
                "await mirror[':id'].${'$'}get({ param: { id: '1' } })",
                "await byId.${'$'}get({ param: { id: '2' } })",
                "direct.mirror[':id'].${'$'}path({ param: { id: '3' } })",
            ),
            findUsageLines(mirrorGetTarget, usage),
        )
        assertEquals(
            setOf(
                "await itemsClient[':id'].${'$'}get({ param: { id: '1' } })",
                "await appClient.mirror[':id'].${'$'}get({ param: { id: '2' } })",
            ),
            findUsageLines(mirrorGetTarget, testFile),
        )

        // Find Usages on POST /mirror finds mounted root testClient(items).index.$post() and excludes GET.
        val mirrorPostTarget = honoUsageTarget(project, "/mirror", setOf("POST"))!!
        assertEquals(setOf("await itemsClient.index.${'$'}post()"), findUsageLines(mirrorPostTarget, testFile))
        assertTrue(findUsageLines(mirrorPostTarget, usage).contains("export type CreateReq = InferRequestType<typeof direct.mirror.${'$'}post>"))
    }

    fun testAppClientProxyAndCompiledDtsResolveViaPackageAndSourceMapAndIsolateBackends() {
        // Backend A: pure .d.ts in backend/dist/app-type.d.ts (no .d.ts.map), bundled style with ReturnType<typeof __hc<AppType>>.
        myFixture.addFileToProject("packages/backend/package.json", """
            {
              "name": "@demo/backend",
              "types": "./dist/app-type.d.ts",
              "dependencies": { "hono": "4.12.18" }
            }
        """.trimIndent())
        myFixture.addFileToProject("packages/backend/tsconfig.json", """
            {
              // comment
              "compilerOptions": {
                "outDir": "./dist",
                "rootDir": "./src",
              },
            }
        """.trimIndent())
        val backendApp = myFixture.addFileToProject("packages/backend/src/server/index.ts", """
            import { Hono } from 'hono'
            const app = new Hono()
                .get('/health', health)
                .post('/ticket/list', listTickets)
                .get('/ticket/:id', getTicket)
            export type AppType = typeof app
            export default app
        """.trimIndent())
        myFixture.addFileToProject("packages/backend/dist/app-type.d.ts", """
            import type { hc as __hc, InferRequestType, InferResponseType } from 'hono/client'
            import type { HonoBase as __HonoBase } from 'hono/hono-base'
            declare const app: __HonoBase<any, {
                '/health': { ${'$'}get: any };
                '/ticket/list': { ${'$'}post: any };
                '/ticket/:id': { ${'$'}get: any };
            }, '/'>;
            export type AppType = typeof app;
            export default app;
            type __UnionToIntersection<U> = (U extends unknown ? (arg: U) => void : never) extends (arg: infer I) => void ? I : never;
            export type AppClient = ReturnType<typeof __hc<AppType>>;
            export type { InferRequestType, InferResponseType };
        """.trimIndent())

        // Backend B: separate package with .d.ts + .d.ts.map and a conflicting /health route.
        myFixture.addFileToProject("packages/admin/package.json", """
            {
              "name": "@demo/admin",
              "dependencies": { "hono": "4.12.18" }
            }
        """.trimIndent())
        val adminApp = myFixture.addFileToProject("packages/admin/src/custom-entry.ts", """
            import { Hono } from 'hono'
            const admin = new Hono().get('/health', adminHealth)
            export type AdminInternalType = typeof admin
        """.trimIndent())
        // Line 1 col 12 (`AppType`) -> src 0 (`../src/custom-entry.ts`), line 2, col 12 (`AdminInternalType`).
        myFixture.addFileToProject("packages/admin/dist/entry.d.ts", """
            declare const admin: any;
            export type AppType = typeof admin;
            //# sourceMappingURL=entry.d.ts.map
        """.trimIndent())
        myFixture.addFileToProject(
            "packages/admin/dist/entry.d.ts.map",
            """{"version":3,"sources":["../src/custom-entry.ts"],"mappings":";YAEY"}""",
        )

        // Backend C: pure .d.ts with NO matching export type in src and TWO root routers, disambiguated by schemaPaths.
        myFixture.addFileToProject("packages/multi/package.json", """{"name":"@demo/multi"}""")
        val multiUsers = myFixture.addFileToProject("packages/multi/src/users.ts", """
            import { Hono } from 'hono'
            export const userApp = new Hono().get('/health', h1).get('/users/profile', p1)
        """.trimIndent())
        myFixture.addFileToProject("packages/multi/src/billing.ts", """
            import { Hono } from 'hono'
            export const billingApp = new Hono().get('/health', h2).get('/billing/invoices', b1)
        """.trimIndent())
        myFixture.addFileToProject("packages/multi/dist/types.d.ts", """
            import type { HonoBase } from 'hono/hono-base'
            import type { Client } from 'hono/client'
            type UnionToIntersection<U> = any
            declare const generated: HonoBase<any, { '/health': any; '/users/profile': any }, '/'>;
            export type MultiAppType = typeof generated;
            export type MultiClient = UnionToIntersection<Client<MultiAppType, string>>;
        """.trimIndent())

        // Mini-program proxy client using AppClient from ../../backend/dist/app-type.d.ts.
        val apiClient = myFixture.addFileToProject("packages/miniprogram/src/api.ts", """
            import { hc } from 'hono/client'
            import type { AppClient, AppType } from '../../backend/dist/app-type.js'
            import type { AppType as AdminType } from '../../admin/dist/entry.d.ts'
            import type { MultiClient } from '../../multi/dist/types'

            function createProxy(segments: string[]): unknown {
                return new Proxy(() => {}, {})
            }
            export function createApiClient(): AppClient {
                return createProxy([]) as AppClient
            }
            export const api = createApiClient()
            export const castApi = createProxy([]) as unknown as AppClient
            export const wrappedApi = wrapClient(hc<AppType>('https://example.com'))
            export const proxiedApi = new Proxy(hc<AppType>('https://example.com'), {})
            export const genericApi = createGeneric<AppType>()
            export const adminApi = hc<AdminType>('https://admin.example.com')
            export const multiApi = createProxy([]) as MultiClient

            function wrapClient<T>(client: T): T {
                return client
            }
            function createGeneric<T>(): ReturnType<typeof hc<T>> {
                return createProxy([]) as ReturnType<typeof hc<T>>
            }
        """.trimIndent())
        val page = myFixture.addFileToProject("packages/miniprogram/src/page.ts", """
            import type { AppClient, InferRequestType, InferResponseType } from '../../backend/dist/app-type'
            import { api, castApi, wrappedApi, proxiedApi, genericApi, adminApi, multiApi } from './api'

            type TicketListReq = InferRequestType<typeof api.ticket.list.${'$'}post>
            type TicketGetRes = InferResponseType<AppClient['ticket'][':id']['${'$'}get']>

            export async function loadPage() {
                await api.health.${'$'}get()
                await api.ticket.list.${'$'}post({ json: { page: 1 } })
                await castApi.ticket[':id'].${'$'}get({ param: { id: '1' } })
                const url = wrappedApi.ticket[':id'].${'$'}path({ param: { id: '2' } })
                await proxiedApi.ticket.list.${'$'}post()
                await genericApi.health.${'$'}get()
                await adminApi.health.${'$'}get()
                await multiApi.health.${'$'}get()
                return url
            }
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        assertGotoTargets(page, "api.health.${'$'}get()", "${'$'}get", backendApp to "'/health'")
        assertGotoTargets(page, "api.ticket.list.${'$'}post(", "${'$'}post", backendApp to "'/ticket/list'")
        assertGotoTargets(page, "castApi.ticket[':id'].${'$'}get(", "${'$'}get", backendApp to "'/ticket/:id'")
        assertGotoTargets(page, "wrappedApi.ticket[':id'].${'$'}path(", "${'$'}path", backendApp to "'/ticket/:id'")
        assertGotoTargets(page, "proxiedApi.ticket.list.${'$'}post()", "${'$'}post", backendApp to "'/ticket/list'")
        assertGotoTargets(page, "genericApi.health.${'$'}get()", "${'$'}get", backendApp to "'/health'")
        assertGotoTargets(page, "typeof api.ticket.list.${'$'}post>", "${'$'}post", backendApp to "'/ticket/list'")
        assertGotoTargets(page, "AppClient['ticket'][':id']['${'$'}get']>", "${'$'}get", backendApp to "'/ticket/:id'")

        // Admin package resolves via .d.ts.map to admin's /health, not backend's /health.
        assertGotoTargets(page, "adminApi.health.${'$'}get()", "${'$'}get", adminApp to "'/health'")

        // Multi-router package disambiguates via HonoBase schemaPaths to userApp, not billingApp.
        assertGotoTargets(page, "multiApi.health.${'$'}get()", "${'$'}get", multiUsers to "'/health'")

        // Verify exact Router resolution for backend (package-scoped AppType) and admin (.d.ts.map), even when dist is excluded.
        val resolver = HonoClientResolver(project)
        val backendAccess = resolver.terminalAccessAtLeaf(page.findElementAt(page.text.indexOf("${'$'}post", page.text.indexOf("api.ticket.list.${'$'}post(")))!!)
        assertTrue("Expected exact Router target, got $backendAccess", backendAccess?.target is HonoClientTarget.Router)
        val adminAccess = resolver.terminalAccessAtLeaf(page.findElementAt(page.text.indexOf("${'$'}get", page.text.indexOf("adminApi.health.")))!!)
        assertTrue("Expected exact Router target via .d.ts.map, got $adminAccess", adminAccess?.target is HonoClientTarget.Router)
        val multiAccess = resolver.terminalAccessAtLeaf(page.findElementAt(page.text.indexOf("${'$'}get", page.text.indexOf("multiApi.health.")))!!)
        assertTrue("Expected Package fallback target, got $multiAccess", multiAccess?.target is HonoClientTarget.Package)

        // Find Usages from backend's POST /ticket/list crosses the .d.ts boundary into miniprogram.
        val ticketListTarget = honoUsageTarget(project, "/ticket/list", setOf("POST"))!!
        assertEquals(
            setOf(
                "type TicketListReq = InferRequestType<typeof api.ticket.list.${'$'}post>",
                "await api.ticket.list.${'$'}post({ json: { page: 1 } })",
                "await proxiedApi.ticket.list.${'$'}post()",
            ),
            findUsageLines(ticketListTarget, page),
        )
        assertEmpty(findUsageLines(ticketListTarget, apiClient))
    }

    fun testWorkspacePackageAliasCopiedNodeModulesAndReExportedDts() {
        myFixture.addFileToProject("packages/api/package.json", """
            {
              "name": "@demo/api",
              "types": "./dist/index.d.ts",
              "dependencies": { "hono": "4.12.18" }
            }
        """.trimIndent())
        val server = myFixture.addFileToProject("packages/api/src/index.ts", """
            import { Hono } from 'hono'
            const app = new Hono().get('/orders/:id', getOrder)
            export type AppType = typeof app
        """.trimIndent())
        myFixture.addFileToProject("packages/api/dist/types.d.ts", """
            import type { hc as __hc } from 'hono/client'
            declare const app: any;
            export type AppType = typeof app;
            export type AppClient = ReturnType<typeof __hc<AppType>>;
        """.trimIndent())
        myFixture.addFileToProject("packages/api/dist/index.d.ts", """
            export type { AppType, AppClient } from './types.js';
        """.trimIndent())

        // Copied (non-symlinked) declaration package inside node_modules matched by package.json name.
        myFixture.addFileToProject("packages/web/node_modules/@demo/api/package.json", """
            { "name": "@demo/api", "types": "./dist/index.d.ts" }
        """.trimIndent())
        myFixture.addFileToProject("packages/web/node_modules/@demo/api/dist/index.d.ts", """
            import type { hc as __hc } from 'hono/client'
            declare const app: any;
            export type AppType = typeof app;
            export type AppClient = ReturnType<typeof __hc<AppType>>;
        """.trimIndent())
        myFixture.addFileToProject("packages/web/tsconfig.json", """
            {
              "compilerOptions": {
                "paths": {
                  "@demo/api-alias": ["../api/dist/index.d.ts"]
                }
              }
            }
        """.trimIndent())
        val web = myFixture.addFileToProject("packages/web/src/orders.ts", """
            import type { AppClient } from '@demo/api-alias'
            import type { AppClient as CopiedClient } from '@demo/api'
            declare const aliasApi: AppClient
            declare const copiedApi: CopiedClient
            export async function load() {
                await aliasApi.orders[':id'].${'$'}get({ param: { id: '1' } })
                await copiedApi.orders[':id'].${'$'}get({ param: { id: '2' } })
            }
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        assertGotoTargets(web, "aliasApi.orders[':id'].${'$'}get(", "${'$'}get", server to "'/orders/:id'")
        assertGotoTargets(web, "copiedApi.orders[':id'].${'$'}get(", "${'$'}get", server to "'/orders/:id'")
    }

    fun testCoexistingJsAndDtsUnionSchemaAndTsConfigOutDirResolve() {
        // Explicit dist/index.js + dist/index.d.ts coexistence (standard tsc output) and .route() union schema.
        myFixture.addFileToProject("packages/svc/package.json", """
            {
              "name": "@demo/svc",
              "main": "./dist/index.js",
              "dependencies": { "hono": "4.12.18" }
            }
        """.trimIndent())
        myFixture.addFileToProject("packages/svc/configs/tsconfig.base.json", """
            {
              "compilerOptions": {
                "outDir": "../out",
                "rootDir": "../src"
              }
            }
        """.trimIndent())
        myFixture.addFileToProject("packages/svc/tsconfig.json", """
            {
              "extends": "./configs/tsconfig.base.json"
            }
        """.trimIndent())
        // Two routers in same package; union schema selects ordersApp, not billingApp.
        val ordersApp = myFixture.addFileToProject("packages/svc/src/orders.ts", """
            import { Hono } from 'hono'
            export const orders = new Hono().get('/health', h1).get('/orders/list', list)
        """.trimIndent())
        myFixture.addFileToProject("packages/svc/src/billing.ts", """
            import { Hono } from 'hono'
            export const billing = new Hono().get('/health', h2).get('/billing/list', bill)
        """.trimIndent())
        val exactSource = myFixture.addFileToProject("packages/svc/src/entry.ts", """
            import { Hono } from 'hono'
            const app = new Hono().get('/entry/ping', ping)
            export type EntryType = typeof app
        """.trimIndent())
        // Competing `EntryType` in another file ensures `tsconfig` `extends` + `outDir` picks `src/entry.ts`
        // rather than relying on `findExportedInPackage` finding a unique export.
        myFixture.addFileToProject("packages/svc/src/shadow-entry.ts", """
            import { Hono } from 'hono'
            const other = new Hono().get('/entry/ping', otherPing)
            export type EntryType = typeof other
        """.trimIndent())
        myFixture.addFileToProject("packages/svc/out/entry.js", "export const app = {};")
        myFixture.addFileToProject("packages/svc/out/entry.d.ts", """
            declare const app: any;
            export type EntryType = typeof app;
        """.trimIndent())
        myFixture.addFileToProject("packages/svc/dist/index.js", "export const app = {};")
        myFixture.addFileToProject("packages/svc/dist/index.d.ts", """
            import type { HonoBase } from 'hono/hono-base'
            import type { hc } from 'hono/client'
            declare const app: HonoBase<any, { '/health': any } | { '/orders/list': any }, '/'>;
            export type UnionAppType = typeof app;
            export type UnionClient = ReturnType<typeof hc<UnionAppType>>;
        """.trimIndent())
        // Companion .js + .d.ts inside copied node_modules where package.json only sets "main": "./dist/index.js".
        myFixture.addFileToProject("packages/app/node_modules/@demo/svc/package.json", """
            { "name": "@demo/svc", "main": "./dist/index.js" }
        """.trimIndent())
        myFixture.addFileToProject("packages/app/node_modules/@demo/svc/dist/index.js", "export {};")
        myFixture.addFileToProject("packages/app/node_modules/@demo/svc/dist/index.d.ts", """
            import type { HonoBase } from 'hono/hono-base'
            import type { hc } from 'hono/client'
            declare const app: HonoBase<any, { '/health': any } | { '/orders/list': any }, '/'>;
            export type UnionAppType = typeof app;
            export type UnionClient = ReturnType<typeof hc<UnionAppType>>;
        """.trimIndent())
        // Unrelated package.json with null "name" must not crash workspace package indexing.
        myFixture.addFileToProject("packages/broken/package.json", """{ "name": null, "main": [] }""")
        // Unexcluded dist/package.json with same name must not poison workspacePackagesByName,
        // and a tsconfig without `outDir` must not match dist/app.js ahead of src/app.ts.
        myFixture.addFileToProject("packages/unexcluded/package.json", """{ "name": "@demo/unexcluded" }""")
        myFixture.addFileToProject("packages/unexcluded/tsconfig.json", """{ "compilerOptions": { "strict": true } }""")
        val unexcludedSrc = myFixture.addFileToProject("packages/unexcluded/src/app.ts", """
            import { Hono } from 'hono'
            export const app = new Hono().get('/ux', ux)
        """.trimIndent())
        myFixture.addFileToProject("packages/unexcluded/dist/package.json", """{ "name": "@demo/unexcluded" }""")
        myFixture.addFileToProject("packages/unexcluded/dist/app.js", "export const app = {};\n")
        val unexcludedDts = myFixture.addFileToProject("packages/unexcluded/dist/app.d.ts", "export declare const app: any;\n")
        myFixture.addFileToProject("packages/app/node_modules/@demo/unexcluded/package.json", """{ "name": "@demo/unexcluded" }""")
        val unexcludedCopiedDts = myFixture.addFileToProject(
            "packages/app/node_modules/@demo/unexcluded/dist/app.d.ts",
            "export declare const app: any;\n",
        )

        val outDir = myFixture.findFileInTempDir("packages/svc/out")!!
        val distDir = myFixture.findFileInTempDir("packages/svc/dist")!!
        PsiTestUtil.addExcludedRoot(module, outDir)
        PsiTestUtil.addExcludedRoot(module, distDir)
        try {
            val consumer = myFixture.addFileToProject("packages/app/src/main.ts", """
                import { hc } from 'hono/client'
                import type { EntryType } from '../../svc/out/entry.js'
                import type { EntryType as EntryExtless } from '../../svc/out/entry'
                import type { UnionClient } from '@demo/svc'
                const e1 = hc<EntryType>('http://localhost')
                const e2 = hc<EntryExtless>('http://localhost')
                declare const u: UnionClient
                export async function run() {
                    await e1.entry.ping.${'$'}get()
                    await e2.entry.ping.${'$'}get()
                    await u.health.${'$'}get()
                }
            """.trimIndent())
            IndexingTestUtil.waitUntilIndexesAreReady(project)

            assertGotoTargets(consumer, "e1.entry.ping.${'$'}get()", "${'$'}get", exactSource to "'/entry/ping'")
            assertGotoTargets(consumer, "e2.entry.ping.${'$'}get()", "${'$'}get", exactSource to "'/entry/ping'")
            assertGotoTargets(consumer, "u.health.${'$'}get()", "${'$'}get", ordersApp to "'/health'")
            val unexcludedRoot = myFixture.findFileInTempDir("packages/unexcluded")!!
            assertEquals(unexcludedRoot, HonoDeclarationSourceResolver.findWorkspacePackageRoot(project, unexcludedCopiedDts))
            val mapped = HonoPackageResolver.findMappedSourceFiles(project, unexcludedRoot, unexcludedDts.virtualFile)
            assertEquals(listOf(unexcludedSrc.virtualFile), mapped)
        } finally {
            PsiTestUtil.removeExcludedRoot(module, outDir)
            PsiTestUtil.removeExcludedRoot(module, distDir)
        }
    }

    fun testClientResolverHandlesCyclesReExportsFieldsRestDestructuringAndScoping() {
        val users = myFixture.addFileToProject("src/users.ts", """
            import { Hono } from 'hono'
            export const users = new Hono()
                .get('/', listUsers)
                .get('/:id', getUser)
        """.trimIndent())
        val writeOnly = myFixture.addFileToProject("src/write.ts", """
            import { Hono } from 'hono'
            export const writeOnly = new Hono().post('/', createUser)
        """.trimIndent())
        val server = myFixture.addFileToProject("src/server.ts", """
            import { Hono } from 'hono'
            import { users } from './users.ts'
            import { writeOnly } from './write.ts'
            const app = new Hono()
                .route('/users', users)
                .route('/users', writeOnly)
            export type AppType = typeof app
            export default app
            namespace Inner {
                export type AppType = typeof writeOnly
            }
            export const other = 1
        """.trimIndent())
        myFixture.addFileToProject("src/api-mod.ts", """
            import { hc } from 'hono/client'
            import type { AppType } from './server.ts'
            export type api = { tag: string }
            export const api = hc<AppType>('http://localhost')
            export const usersEndpoint = api.users
            export function createClient(): typeof api
            export function createClient(url: string): typeof api
            export function createClient(url = 'http://localhost') {
                return hc<AppType>(url)
            }
            export default createClient
        """.trimIndent())
        myFixture.addFileToProject("src/reexport-a.ts", """
            import type { AppType as ServerAppType } from './server.ts'
            export { api as default, default as makeDefault } from './api-mod.ts'
            export type { AppType } from './missing-module.ts'
            type AppType = ServerAppType
        """.trimIndent())
        myFixture.addFileToProject("src/api-type-only.ts", """
            export type api = { onlyType: true }
        """.trimIndent())
        myFixture.addFileToProject("src/api-iface-only.ts", """
            export interface api { onlyInterface: true }
        """.trimIndent())
        myFixture.addFileToProject("src/reexport-star.ts", """
            export type { api } from './api-type-only.ts'
            export * from './api-mod.ts'
        """.trimIndent())
        myFixture.addFileToProject("src/reexport-iface-star.ts", """
            export type { api } from './api-iface-only.ts'
            export * from './api-mod.ts'
        """.trimIndent())
        myFixture.addFileToProject("src/barrel-mixed.ts", """
            export { api as mixedApi } from './api-mod.ts'
            export type { AppType as MixedAppType } from './server.ts'
            export * from './api-type-only.ts'
        """.trimIndent())
        val usage = myFixture.addFileToProject("src/usage.ts", """
            import { hc } from 'hono/client'
            import { testClient } from 'hono/testing'
            import * as ns from './api-mod.ts'
            import { default as defApi, makeDefault } from './reexport-a.ts'
            import { api as starApi, createClient } from './reexport-star.ts'
            import { api as ifaceStarApi } from './reexport-iface-star.ts'
            import { mixedApi, type MixedAppType } from './barrel-mixed.ts'
            import { writeOnly } from './write.ts'
            import type { AppType } from './server.ts'
            import type { AppType as MissingAppType } from './reexport-a.ts'

            type LoopA = LoopA
            type LoopB = LoopC
            type LoopC = LoopB
            declare const loop1: ReturnType<LoopA>
            declare const loop2: ReturnType<LoopB>
            type Id<T> = T
            type Wrap<U> = Id<ReturnType<typeof hc<U>>>
            type WithClient<T, C = ReturnType<typeof hc<T>>> = C
            type SelfDefault<T = SelfDefault & SelfDefault> = T
            const nestedTypeApi = hc<Id<Id<AppType>>>('http://localhost')
            declare const wrappedTypeApi: Wrap<AppType>
            declare const defaultTypeParamApi: WithClient<AppType>
            declare const selfDefaultApi: SelfDefault
            const missingReExportApi = hc<MissingAppType>('http://localhost')

            function wrap<T>(x: T): T { return x }
            export const goodExported = wrap(wrap(hc<AppType>('http://localhost')))
            // Enters `goodExported` at depth 27 so `inCapturedScope` hits MAX_DEPTH = 32 inside `goodExported`'s first `wrap`.
            const deepTruncated = wrap(wrap(wrap(wrap((((goodExported)))))))
            function branch(cond: boolean, x: any) {
                if (cond) return wrap(wrap(wrap(wrap(wrap(x)))))
                return x
            }
            const branchedApi = branch(true, wrap(hc<AppType>('http://localhost')))
            const mixedTypeApi = hc<MixedAppType>('http://localhost')
            const nestedWrapApi = wrap(wrap(hc<AppType>('http://localhost')))
            function makeOuter<T>() {
                const inner = () => hc<T>('http://localhost')
                return inner()
            }
            const closureApi = makeOuter<AppType>()
            function pick({ users: u }: any) { return u }
            const pickedUsers = pick(starApi)
            function takeRest(...args: any[]) { return args }
            const restResult = takeRest(starApi)
            function withDefault(c: any = starApi) { return c }
            const defaultOverridden = withDefault({})
            function shadowedTypeParam(AppType: string) {
                return hc<AppType>('http://localhost').users.${'$'}get()
            }
            function makeTest<R>(r: R) { return testClient(r as any) }
            const writeTest = makeTest(writeOnly)

            class Repo {
                private readonly api = hc<AppType>('http://localhost')
                readonly usersEndpoint = starApi.users
                async load() {
                    await this.api.users.${'$'}get()
                    await this.usersEndpoint.${'$'}get()
                }
            }

            const ctx = { api: starApi }
            const { ...restObj } = starApi
            const { ...users } = starApi
            const { ...${'$'}get } = starApi.users
            const { ${'$'}get: terminalWithDefault = starApi } = starApi.users

            export async function run() {
                await loop1.users.${'$'}get()
                await loop2.users.${'$'}get()
                await selfDefaultApi.users.${'$'}get()
                await deepTruncated.users.${'$'}get()
                await goodExported.users.${'$'}get()
                await branchedApi.users.${'$'}get()
                await ifaceStarApi.users.${'$'}get()
                await mixedApi.users.${'$'}get()
                await mixedTypeApi.users.${'$'}get()
                await defaultTypeParamApi.users.${'$'}get()
                await nestedTypeApi.users.${'$'}get()
                await wrappedTypeApi.users.${'$'}get()
                await nestedWrapApi.users.${'$'}get()
                await closureApi.users.${'$'}get()
                await pickedUsers.${'$'}get()
                await defApi.users.${'$'}get()
                await makeDefault().users.${'$'}get()
                await createClient('http://x').users.${'$'}get()
                await ctx.api.users.${'$'}get()
                await ns.api.users.${'$'}get()
                await ns.usersEndpoint.${'$'}get()
                await restResult.users.${'$'}get()
                await defaultOverridden.users.${'$'}get()
                await missingReExportApi.users.${'$'}get()
                await users.${'$'}get()
                await restObj.users.${'$'}get()
                await terminalWithDefault.users.${'$'}get()
                writeTest.index.${'$'}url()
            }
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        val listTarget = users to "'/'"
        // Circular ReturnType<Loop> must terminate without StackOverflowError.
        assertEmpty(gotoTargets(usage, "loop1.users.${'$'}get()", "${'$'}get"))
        assertEmpty(gotoTargets(usage, "loop2.users.${'$'}get()", "${'$'}get"))
        assertEmpty(gotoTargets(usage, "selfDefaultApi.users.${'$'}get()", "${'$'}get"))
        // Hitting MAX_DEPTH through `deepTruncated` must not poison the exported cache for `goodExported`.
        assertEmpty(gotoTargets(usage, "deepTruncated.users.${'$'}get()", "${'$'}get"))
        assertGotoTargets(usage, "goodExported.users.${'$'}get()", "${'$'}get", listTarget)
        assertGotoTargets(usage, "branchedApi.users.${'$'}get()", "${'$'}get", listTarget)
        assertGotoTargets(usage, "ifaceStarApi.users.${'$'}get()", "${'$'}get", listTarget)
        assertGotoTargets(usage, "mixedApi.users.${'$'}get()", "${'$'}get", listTarget)
        assertGotoTargets(usage, "mixedTypeApi.users.${'$'}get()", "${'$'}get", listTarget)
        assertGotoTargets(usage, "defaultTypeParamApi.users.${'$'}get()", "${'$'}get", listTarget)

        // Nested generics, nested wrap, inner closure, destructured param, merged export, overloaded factory, re-exports.
        assertGotoTargets(usage, "nestedTypeApi.users.${'$'}get()", "${'$'}get", listTarget)
        assertGotoTargets(usage, "wrappedTypeApi.users.${'$'}get()", "${'$'}get", listTarget)
        assertGotoTargets(usage, "nestedWrapApi.users.${'$'}get()", "${'$'}get", listTarget)
        assertGotoTargets(usage, "closureApi.users.${'$'}get()", "${'$'}get", listTarget)
        assertGotoTargets(usage, "pickedUsers.${'$'}get()", "${'$'}get", listTarget)
        assertGotoTargets(usage, "defApi.users.${'$'}get()", "${'$'}get", listTarget)
        assertGotoTargets(usage, "makeDefault().users.${'$'}get()", "${'$'}get", listTarget)
        assertGotoTargets(usage, "createClient('http://x').users.${'$'}get()", "${'$'}get", listTarget)
        assertGotoTargets(usage, "this.api.users.${'$'}get()", "${'$'}get", listTarget)
        assertGotoTargets(usage, "return hc<AppType>('http://localhost').users.${'$'}get()", "${'$'}get", listTarget)

        // Negative cases: rest param, overridden default param, missing re-export (must not pick local alias), rest destructuring.
        assertEmpty(gotoTargets(usage, "restResult.users.${'$'}get()", "${'$'}get"))
        assertEmpty(gotoTargets(usage, "defaultOverridden.users.${'$'}get()", "${'$'}get"))
        assertEmpty(gotoTargets(usage, "missingReExportApi.users.${'$'}get()", "${'$'}get"))
        assertEmpty(gotoTargets(usage, "await users.${'$'}get()", "${'$'}get"))
        assertEmpty(gotoTargets(usage, "restObj.users.${'$'}get()", "${'$'}get"))
        assertEmpty(gotoTargets(usage, "terminalWithDefault.users.${'$'}get()", "${'$'}get"))
        assertEmpty(gotoTargets(usage, "const { ...${'$'}get } = starApi.users", "${'$'}get"))

        // segmentAccess must NOT hijack Go to Declaration on fields or namespace exports holding sub-clients.
        assertEmpty(gotoTargets(usage, "ns.usersEndpoint.${'$'}get()", "usersEndpoint"))
        assertEmpty(gotoTargets(usage, "this.usersEndpoint.${'$'}get()", "usersEndpoint"))

        // Find Usages for GET /users includes field, object property, namespace import, and EXCLUDES writeOnly.$url().
        val getUsersTarget = honoUsageTarget(project, "/users", setOf("GET"))!!
        val found = findUsageLines(getUsersTarget, usage)
        assertTrue(found.toString(), "await this.api.users.${'$'}get()" in found)
        assertTrue(found.toString(), "await ctx.api.users.${'$'}get()" in found)
        assertTrue(found.toString(), "await ns.api.users.${'$'}get()" in found)
        assertTrue(found.toString(), "await ns.usersEndpoint.${'$'}get()" in found)
        assertFalse(found.toString(), "writeTest.index.${'$'}url()" in found)

        // Find Usages for POST /users DOES include writeTest.index.$url().
        val postUsersFound = findUsageLines(honoUsageTarget(project, "/users", setOf("POST"))!!, usage)
        assertTrue(postUsersFound.toString(), "writeTest.index.${'$'}url()" in postUsersFound)
        assertNotNull(server)
        assertNotNull(writeOnly)
    }

    fun testResolveRelativeWithinBlocksTraversalSchemesUncAndCacheInvalidates() {
        val pkgServer = myFixture.addFileToProject("pkg/src/server.ts", """
            import { Hono } from 'hono'
            export const serverApp = new Hono().get('/ping', ping)
        """.trimIndent())
        myFixture.addFileToProject("pkg/src/index.ts", "export { serverApp as default } from './server.ts'\n")
        myFixture.addFileToProject("pkg/package.json", """{ "name": "@demo/pkg" }""")
        myFixture.addFileToProject("pkg/node_modules/ext-hono-pkg/package.json", """{ "name": "ext-hono-pkg", "types": "./index.d.ts" }""")
        myFixture.addFileToProject("pkg/node_modules/ext-hono-pkg/index.d.ts", """
            import type { Hono } from 'hono'
            export type ExternalApp = Hono<any, { '/ping': any }, '/'>;
            export declare const extApp: ExternalApp;
        """.trimIndent())
        myFixture.addFileToProject("other/secret.map", """{"version":3,"sources":["../pkg/src/server.ts"],"mappings":"AAAA"}""")
        val dts = myFixture.addFileToProject("pkg/dist/index.d.ts", """
            import type { ExternalApp, extApp } from 'ext-hono-pkg';
            declare const app: any;
            declare const version: string;
            export type Version = typeof version;
            export type BadWrap = Readonly<string>;
            export type ExtAlias = ExternalApp;
            export type ExtWrapped = Readonly<typeof extApp>;
            export type CycleSelf = CycleSelf & CycleSelf & CycleSelf & CycleSelf & CycleSelf & CycleSelf & CycleSelf & CycleSelf;
            export type AppType = typeof app;
            export default app;
            //# sourceMappingURL=../../../outside/secret.map
        """.trimIndent())
        val mapFile = myFixture.addFileToProject("pkg/dist/bundle.js.map", """{"version":3,"sources":[],"mappings":""}""")
        val pkgDir = myFixture.findFileInTempDir("pkg")!!
        val distDir = myFixture.findFileInTempDir("pkg/dist")!!

        // Path traversal, URI schemes, drive letters, UNC paths, NUL, and jar `!` are all blocked.
        for (bad in listOf(
            "../other/secret.map",
            "/other/secret.map",
            "\\other\\secret.map",
            "//attacker/share/x.map",
            "\\\\attacker\\share\\x.map",
            "C:\\Windows\\win.ini",
            "file:///etc/passwd",
            "jar:file:/a.jar!/b",
            "a!/b",
            "a\u0000b",
            "",
        )) {
            assertNull("Expected blocked path: $bad", HonoPackageResolver.resolveRelativeWithin(distDir, pkgDir, bad))
        }
        assertNotNull(HonoPackageResolver.resolveRelativeWithin(distDir, pkgDir, "../src/server.ts"))
        assertNull(HonoPackageResolver.readBoundedText(dts.virtualFile, 4))
        assertNotNull(HonoPackageResolver.readBoundedText(dts.virtualFile, dts.text.toByteArray().size.toLong()))

        // node_modules entry rejects traversal specifiers.
        myFixture.addFileToProject("consumer/node_modules/@demo/pkg/package.json", """{ "name": "@demo/pkg", "types": "./index.d.ts" }""")
        val nmDts = myFixture.addFileToProject("consumer/node_modules/@demo/pkg/index.d.ts", """
            export type AppType = any;
        """.trimIndent())
        val consumer = myFixture.addFileToProject("consumer/index.ts", "export const x = 1\n")
        assertNull(HonoPackageResolver.resolveNodeModulesEntry(consumer, "@demo/.."))
        assertNull(HonoPackageResolver.resolveNodeModulesEntry(consumer, "@demo/pkg/../../other/secret"))
        assertNull(HonoPackageResolver.resolveNodeModulesEntry(consumer, "file:///etc/passwd"))
        assertNull(HonoPackageResolver.resolveNodeModulesEntry(consumer, "C:\\foo"))
        assertNotNull(HonoPackageResolver.resolveNodeModulesEntry(consumer, "@demo/pkg"))

        // Unsaved package.json edit invalidates workspace package cache immediately.
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        assertEquals(pkgDir, HonoDeclarationSourceResolver.findWorkspacePackageRoot(project, nmDts))
        val pkgManifest = myFixture.findFileInTempDir("pkg/package.json")!!
        val manifestDoc = FileDocumentManager.getInstance().getDocument(pkgManifest)!!
        WriteCommandAction.runWriteCommandAction(project) {
            manifestDoc.setText("""{ "name": "@demo/renamed" }""")
        }
        PsiDocumentManager.getInstance(project).commitDocument(manifestDoc)
        assertNull(HonoDeclarationSourceResolver.findWorkspacePackageRoot(project, nmDts))

        // In-place VFS update inside node_modules invalidates declaration cache.
        val nmManifest = myFixture.findFileInTempDir("consumer/node_modules/@demo/pkg/package.json")!!
        WriteCommandAction.runWriteCommandAction(project) {
            VfsUtil.saveText(nmManifest, """{ "name": "@demo/renamed", "types": "./index.d.ts" }""")
        }
        assertEquals(pkgDir, HonoDeclarationSourceResolver.findWorkspacePackageRoot(project, nmDts))

        // Saving a `.map` file must not invalidate routeGraph, and `.d.ts` `typeof version` / `Readonly<string>` are rejected
        // while `export { app as default } from './server.ts'` still resolves to the exact Router target.
        val client = myFixture.addFileToProject("consumer/client.ts", """
            import { hc } from 'hono/client'
            import type { AppType, Version, BadWrap, ExtAlias, ExtWrapped, CycleSelf } from '../pkg/dist/index.d.ts'
            const good = hc<AppType>('http://localhost')
            const badVer = hc<Version>('http://localhost')
            const badWrap = hc<BadWrap>('http://localhost')
            const badExt = hc<ExtAlias>('http://localhost')
            const badExtWrap = hc<ExtWrapped>('http://localhost')
            const badCycle = hc<CycleSelf>('http://localhost')
            export async function run() {
                await good.ping.${'$'}get()
                await badVer.ping.${'$'}get()
                await badWrap.ping.${'$'}get()
                await badExt.ping.${'$'}get()
                await badExtWrap.ping.${'$'}get()
                await badCycle.ping.${'$'}get()
            }
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        assertGotoTargets(client, "good.ping.${'$'}get()", "${'$'}get", pkgServer to "'/ping'")
        val goodLeaf = client.findElementAt(client.text.indexOf("${'$'}get", client.text.indexOf("good.ping.")))!!
        assertTrue(HonoClientResolver(project).terminalAccessAtLeaf(goodLeaf)?.target is HonoClientTarget.Router)
        assertEmpty(gotoTargets(client, "badVer.ping.${'$'}get()", "${'$'}get"))
        assertEmpty(gotoTargets(client, "badWrap.ping.${'$'}get()", "${'$'}get"))
        assertEmpty(gotoTargets(client, "badExt.ping.${'$'}get()", "${'$'}get"))
        assertEmpty(gotoTargets(client, "badExtWrap.ping.${'$'}get()", "${'$'}get"))
        assertEmpty(gotoTargets(client, "badCycle.ping.${'$'}get()", "${'$'}get"))

        val stampBefore = HonoProjectModel.modificationStamp(project)
        WriteCommandAction.runWriteCommandAction(project) {
            VfsUtil.saveText(mapFile.virtualFile, """{"version":3,"sources":["a.ts"],"mappings":"AAAA"}""")
        }
        assertEquals(stampBefore, HonoProjectModel.modificationStamp(project))
    }

    private fun gotoTargets(file: PsiFile, snippet: String, token: String): List<PsiElement> {
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        val snippetOffset = file.text.indexOf(snippet)
        assertTrue("Missing snippet in ${file.name}: $snippet", snippetOffset >= 0)
        val tokenOffset = file.text.indexOf(token, snippetOffset)
        assertTrue("Missing token '$token' in snippet '$snippet'", tokenOffset >= 0)
        val leaf = file.findElementAt(tokenOffset) ?: return emptyList()
        return HonoClientGotoDeclarationHandler().getGotoDeclarationTargets(leaf, tokenOffset, myFixture.editor)?.toList()
            ?: emptyList()
    }

    private fun assertGotoTargets(
        file: PsiFile,
        snippet: String,
        token: String,
        expected: Pair<PsiFile, String>,
        lastOccurrence: Boolean = false,
        secondTarget: Pair<PsiFile, String>? = null,
        lastSecond: Boolean = false,
    ) {
        val actual = gotoTargets(file, snippet, token).map { it.containingFile.virtualFile.path to it.textOffset }.toSet()
        fun locate(pair: Pair<PsiFile, String>, last: Boolean): Pair<String, Int> {
            val offset = if (last) pair.first.text.lastIndexOf(pair.second) else pair.first.text.indexOf(pair.second)
            assertTrue("Missing ${pair.second} in ${pair.first.name}", offset >= 0)
            return pair.first.virtualFile.path to offset
        }
        val expectedSet = buildSet {
            add(locate(expected, lastOccurrence))
            if (secondTarget != null) add(locate(secondTarget, lastSecond))
        }
        assertEquals("Unexpected goto targets for '$snippet' at '$token'", expectedSet, actual)
    }

    private fun assertUrlResolvesTo(
        file: PsiFile,
        snippet: String,
        token: String,
        expectedFile: PsiFile,
        expectedLiteral: String,
        checkAtEnd: Boolean = true,
    ) {
        val expectedOffset = expectedFile.text.indexOf(expectedLiteral)
        assertTrue("Missing $expectedLiteral in ${expectedFile.name}", expectedOffset >= 0)
        assertUrlResolvesToAny(file, snippet, token, setOf(expectedFile.virtualFile.path to expectedOffset), checkAtEnd)
    }

    private fun assertUrlResolvesToAny(
        file: PsiFile,
        snippet: String,
        token: String,
        expected: Set<Pair<String, Int>>,
        checkAtEnd: Boolean = true,
    ) {
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        val snippetOffset = file.text.indexOf(snippet)
        assertTrue("Missing snippet: $snippet", snippetOffset >= 0)
        val offset = file.text.indexOf(token, snippetOffset)
        assertTrue("Missing token '$token' in '$snippet'", offset >= 0)
        val element = file.findElementAt(offset)!!.parent as? JSLiteralExpression
            ?: file.findElementAt(offset)!!.parent.parent as JSLiteralExpression
        val localOffset = offset - element.textRange.startOffset
        val urlRefs = element.references.filterIsInstance<UrlPathReference>()
            .let { refs ->
                val covering = refs.filter { it.rangeInElement.containsOffset(localOffset) }
                val base = covering.ifEmpty { refs }
                if (checkAtEnd) base.filter { it.isAtEnd } else base
            }
        assertTrue("Expected UrlPathReference at '$snippet', found ${element.references.toList()}", urlRefs.isNotEmpty())
        val targets = urlRefs.flatMap { it.unifiedPomTarget?.resolvedTargets.orEmpty() }
            .mapNotNull { it.resolveToPsiElement() }
            .map { it.containingFile.virtualFile.path to it.textOffset }
            .toSet()
        assertEquals("Unexpected URL resolution for '$snippet'", expected, targets)
        if (expected.isEmpty()) return
        val navTargets = GotoDeclarationAction.findAllTargetElements(project, myFixture.editor, offset)
        assertTrue("Expected GotoDeclaration targets for '$snippet'", navTargets.isNotEmpty())
    }

    private fun findUsageLines(target: PsiElement, file: PsiFile): Set<String> {
        val doc = FileDocumentManager.getInstance().getDocument(file.virtualFile)!!
        val lines = doc.text.lines()
        return myFixture.findUsages(target)
            .filter { it.virtualFile == file.virtualFile }
            .map { lines[doc.getLineNumber(it.navigationOffset)].trim() }
            .toSet()
    }
}
