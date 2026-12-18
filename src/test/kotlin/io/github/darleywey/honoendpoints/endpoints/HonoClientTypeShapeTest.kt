package io.github.darleywey.honoendpoints.endpoints

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.darleywey.honoendpoints.analysis.HonoClientResolver
import io.github.darleywey.honoendpoints.analysis.HonoClientTarget
import io.github.darleywey.honoendpoints.gutter.honoUsageTarget

class HonoClientTypeShapeTest : BasePlatformTestCase() {
    fun testNarrowClientLeadingSlashPathsAndInlineImportSchemasResolveAndFindUsages() {
        myFixture.addFileToProject("tsconfig.json", """
            {
              "compilerOptions": {
                "baseUrl": ".",
                "paths": {
                  "/*": ["miniprogram/*"]
                }
              },
              "include": ["miniprogram/**/*.ts"],
              "exclude": ["node_modules", "backend"]
            }
        """.trimIndent())
        myFixture.addFileToProject("backend/package.json", """
            {
              "name": "memo-ticket-backend",
              "main": "index.js",
              "dependencies": { "hono": "4.13.23" }
            }
        """.trimIndent())
        myFixture.addFileToProject("backend/tsconfig.json", """
            {
              "compilerOptions": {
                "outDir": "dist",
                "rootDir": "."
              },
              "include": ["src"]
            }
        """.trimIndent())
        val ticketRoutes = myFixture.addFileToProject("backend/src/ticket/routes.ts", """
            import { Hono } from 'hono'
            export const ticketRoutes = new Hono()
                .post('/list', listTickets)
            export type AppType = typeof ticketRoutes
            export default ticketRoutes
        """.trimIndent())
        val trainRoutes = myFixture.addFileToProject("backend/src/train/routes.ts", """
            import { Hono } from 'hono'
            const trainRoutes = new Hono()
                .get('/:cityCode', getCity)
            export type AppType = typeof trainRoutes
            export default trainRoutes
        """.trimIndent())
        myFixture.addFileToProject("backend/src/app.ts", """
            import { Hono } from 'hono'
            import ticketRoutes from './ticket/routes.js'
            import train from './train/routes.js'
            const app = new Hono()
                .route('/ticket', ticketRoutes)
                .route('/train', train)
            export type AppType = typeof app
            export default app
        """.trimIndent())
        myFixture.addFileToProject("backend/types/app.d.ts", """
            import type { hc as __hc } from 'hono/client'
            declare const app: import('hono/hono-base').HonoBase<
                import('hono/types').BlankEnv,
                import('hono/types').BlankSchema
                    | import('hono/types').MergeSchemaPath<{ '/list': { ${'$'}post: any } }, '/ticket'>
                    | import('hono/types').MergeSchemaPath<{ '/:cityCode': { ${'$'}get: any } }, '/train'>,
                '/',
                '/'
            >;
            export type AppType = typeof app;
            export default app;
            export type AppClient = ReturnType<typeof __hc<AppType>>;
        """.trimIndent())

        // Separate package with NO filename-matched source and TWO root routers, disambiguated via
        // inline `import("hono/hono-base").HonoBase` + nested `import("hono/types").MergeSchemaPath`.
        myFixture.addFileToProject("packages/inline-schema/package.json", """{"name":"@demo/inline-schema"}""")
        val ordersApp = myFixture.addFileToProject("packages/inline-schema/src/orders.ts", """
            import { Hono } from 'hono'
            const items = new Hono().post('/list', listOrders)
            export const orders = new Hono().get('/health', ordersHealth).route('/orders', items)
        """.trimIndent())
        myFixture.addFileToProject("packages/inline-schema/src/billing.ts", """
            import { Hono } from 'hono'
            export const billing = new Hono().get('/health', billingHealth).get('/billing/invoices', listInvoices)
        """.trimIndent())
        myFixture.addFileToProject("packages/inline-schema/types/bundled-client.d.ts", """
            import type { hc as __hc } from 'hono/client'
            declare const generated: import('hono/hono-base').HonoBase<
                import('hono/types').BlankEnv,
                import('hono/types').BlankSchema
                    | import('hono/types').MergeSchemaPath<{ '/health': { ${'$'}get: any } }, '/'>
                    | import('hono/types').MergeSchemaPath<
                        import('hono/types').MergeSchemaPath<{ '/list': { ${'$'}post: any } }, '/'>,
                        '/orders'
                    >,
                '/'
            >;
            export type BundledAppType = typeof generated;
            export type BundledClient = ReturnType<typeof __hc<BundledAppType>>;
            declare const foreign: import('not-hono').HonoBase<any, { '/health': any }, '/'>;
            export type ForeignAppType = typeof foreign;
            export type ForeignClient = ReturnType<typeof __hc<ForeignAppType>>;
        """.trimIndent())

        myFixture.addFileToProject("miniprogram/services/backend/client.ts", """
            import type { AppClient, AppType } from '../../../backend/types/app'
            import type { BundledClient, ForeignClient } from '../../../packages/inline-schema/types/bundled-client'

            type SupportedClientAction = '${'$'}get' | '${'$'}post' | '${'$'}path'
            type NarrowArgs<Args extends unknown[]> = Args
            type NarrowResponse<R> = R

            type NarrowClient<T> = {
                [K in keyof T as K extends `${'$'}${'$'}{string}`
                    ? K extends SupportedClientAction
                        ? K
                        : never
                    : K]: T[K] extends (...args: infer Args) => Promise<infer R>
                    ? (...args: NarrowArgs<Args>) => Promise<NarrowResponse<R>>
                    : T[K] extends (...args: infer Args) => infer R
                        ? (...args: NarrowArgs<Args>) => R
                        : NarrowClient<T[K]>
            }

            type DeepReadonly<T> = T extends (...args: any[]) => any
                ? T
                : { readonly [K in keyof T]: DeepReadonly<T[K]> }
            type DeepObjectWrap<T> = T extends object
                ? { [K in keyof T]: DeepObjectWrap<T[K]> }
                : T
            type RecordUnknownWrap<T> = T extends Record<string, unknown>
                ? { [K in keyof T]: RecordUnknownWrap<T[K]> }
                : never
            type EmptyObjectWrap<T> = T extends {} ? T : never
            type NonNullishClient<T> = T extends null | undefined ? never : T
            type NonDistributiveClient<T> = [T] extends [never] ? never : T
            type ExcludeDelete<T> = { [K in keyof T as Exclude<K, '${'$'}delete'>]: ExcludeDelete<T[K]> }
            type ExtractSubset<T> = { [K in keyof T as Extract<K, 'ticket' | 'list' | '${'$'}post'>]: ExtractSubset<T[K]> }
            type InnerWrap<U> = { readonly [P in keyof U]: InnerWrap<U[P]> }
            type OuterWrap<T> = { [K in keyof T]: InnerWrap<T[K]> }
            type KeepSecond<A, B> = B
            type MultiArgWrap<T> = { [K in keyof T]: KeepSecond<T[K], T[K]> }

            function createProxy(segments: string[]): unknown {
                return new Proxy(() => {}, {})
            }
            function createApiClient(): NarrowClient<AppClient> {
                return createProxy([]) as NarrowClient<AppClient>
            }

            export const api = createApiClient()
            export const cachedPublicApi = createApiClient()
            export const readonlyApi = createProxy([]) as DeepReadonly<AppClient>
            export const objectWrapApi = createProxy([]) as DeepObjectWrap<AppClient>
            export const recordUnknownApi = createProxy([]) as RecordUnknownWrap<AppClient>
            export const emptyObjApi = createProxy([]) as EmptyObjectWrap<AppClient>
            export const nonNullishApi = createProxy([]) as NonNullishClient<AppClient>
            export const nonDistributiveApi = createProxy([]) as NonDistributiveClient<AppClient>
            export const excludedApi = createProxy([]) as ExcludeDelete<AppClient>
            export const extractedApi = createProxy([]) as ExtractSubset<AppClient>
            export const nestedWrapApi = createProxy([]) as OuterWrap<AppClient>
            export const multiArgApi = createProxy([]) as MultiArgWrap<AppClient>
            export const inlineMappedApi = createProxy([]) as { [K in keyof AppClient]: AppClient[K] }
            export const typeofMappedApi = createProxy([]) as { [K in keyof typeof api]: (typeof api)[K] }
            export const bundledApi = createProxy([]) as NarrowClient<BundledClient>
            export const foreignApi = createProxy([]) as ForeignClient
            export const valueImportHcApi = import('hono/client').hc<AppType>('http://localhost')
        """.trimIndent())

        val ticketsApi = myFixture.addFileToProject("miniprogram/services/tickets/api.ts", """
            import {
                api,
                cachedPublicApi,
                readonlyApi,
                objectWrapApi,
                recordUnknownApi,
                emptyObjApi,
                nonNullishApi,
                nonDistributiveApi,
                excludedApi,
                extractedApi,
                nestedWrapApi,
                multiArgApi,
                inlineMappedApi,
                typeofMappedApi,
                bundledApi,
                foreignApi,
                valueImportHcApi,
            } from '/services/backend/client'

            export type TicketListReq = typeof api.ticket.list.${'$'}post

            export async function run() {
                await api.ticket.list.${'$'}post({ json: { page: 1 } })
                await cachedPublicApi.train[':cityCode'].${'$'}get({ param: { cityCode: '110000' } })
                await readonlyApi.ticket.list.${'$'}post()
                await objectWrapApi.ticket.list.${'$'}post()
                await recordUnknownApi.ticket.list.${'$'}post()
                await emptyObjApi.ticket.list.${'$'}post()
                await nonNullishApi.ticket.list.${'$'}post()
                await nonDistributiveApi.ticket.list.${'$'}post()
                await excludedApi.ticket.list.${'$'}post()
                await extractedApi.ticket.list.${'$'}post()
                await nestedWrapApi.ticket.list.${'$'}post()
                await multiArgApi.ticket.list.${'$'}post()
                await inlineMappedApi.ticket.list.${'$'}post()
                await typeofMappedApi.ticket.list.${'$'}post()
                await bundledApi.health.${'$'}get()
                await bundledApi.orders.list.${'$'}post()
                await foreignApi.health.${'$'}get()
                await valueImportHcApi.ticket.list.${'$'}post()
            }
        """.trimIndent())
        val ticketsTypes = myFixture.addFileToProject("miniprogram/services/tickets/types.ts", """
            import type { api } from '/services/backend/client'
            export type TicketPostRef = typeof api.ticket.list.${'$'}post
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        assertGotoTargets(ticketsApi, "api.ticket.list.${'$'}post({", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsApi, "typeof api.ticket.list.${'$'}post", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsTypes, "typeof api.ticket.list.${'$'}post", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsApi, "cachedPublicApi.train[':cityCode'].${'$'}get(", "${'$'}get", trainRoutes to "'/:cityCode'")
        assertGotoTargets(ticketsApi, "cachedPublicApi.train[':cityCode'].${'$'}get(", ":cityCode", trainRoutes to "'/:cityCode'")
        assertGotoTargets(ticketsApi, "readonlyApi.ticket.list.${'$'}post()", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsApi, "objectWrapApi.ticket.list.${'$'}post()", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsApi, "recordUnknownApi.ticket.list.${'$'}post()", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsApi, "emptyObjApi.ticket.list.${'$'}post()", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsApi, "nonNullishApi.ticket.list.${'$'}post()", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsApi, "nonDistributiveApi.ticket.list.${'$'}post()", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsApi, "excludedApi.ticket.list.${'$'}post()", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsApi, "extractedApi.ticket.list.${'$'}post()", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsApi, "nestedWrapApi.ticket.list.${'$'}post()", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsApi, "multiArgApi.ticket.list.${'$'}post()", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsApi, "inlineMappedApi.ticket.list.${'$'}post()", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsApi, "typeofMappedApi.ticket.list.${'$'}post()", "${'$'}post", ticketRoutes to "'/list'")
        assertGotoTargets(ticketsApi, "bundledApi.health.${'$'}get()", "${'$'}get", ordersApp to "'/health'")
        assertGotoTargets(ticketsApi, "bundledApi.orders.list.${'$'}post()", "${'$'}post", ordersApp to "'/list'")

        // Inline `import()` must stay restricted to type-only Hono modules.
        assertEmpty(gotoTargets(ticketsApi, "foreignApi.health.${'$'}get()", "${'$'}get"))
        assertEmpty(gotoTargets(ticketsApi, "valueImportHcApi.ticket.list.${'$'}post()", "${'$'}post"))

        // Exact Router target for backend/types/app.d.ts -> backend/src/app.ts.
        val apiLeaf = ticketsApi.findElementAt(ticketsApi.text.indexOf("${'$'}post", ticketsApi.text.indexOf("api.ticket.list.${'$'}post({")))!!
        assertTrue(HonoClientResolver(project).terminalAccessAtLeaf(apiLeaf)?.target is HonoClientTarget.Router)

        // Package fallback target disambiguated by inline import() + MergeSchemaPath schema keys.
        val bundledLeaf = ticketsApi.findElementAt(ticketsApi.text.indexOf("${'$'}get", ticketsApi.text.indexOf("bundledApi.health.")))!!
        val bundledTarget = HonoClientResolver(project).terminalAccessAtLeaf(bundledLeaf)?.target as? HonoClientTarget.Package
        assertNotNull("Expected Package target for bundledApi", bundledTarget)
        assertTrue("Expected /orders/list in schemaPaths: ${bundledTarget!!.schemaPaths}", "/orders/list" in bundledTarget.schemaPaths)
        assertTrue("Expected /health in schemaPaths: ${bundledTarget.schemaPaths}", "/health" in bundledTarget.schemaPaths)

        // Find Usages from backend POST /ticket/list finds miniprogram usages across `/services/backend/client`.
        val ticketListTarget = honoUsageTarget(project, "/ticket/list", setOf("POST"))!!
        val foundApi = findUsageLines(ticketListTarget, ticketsApi)
        assertTrue(foundApi.toString(), "await api.ticket.list.${'$'}post({ json: { page: 1 } })" in foundApi)
        assertTrue(foundApi.toString(), "export type TicketListReq = typeof api.ticket.list.${'$'}post" in foundApi)
        assertEquals(
            setOf("export type TicketPostRef = typeof api.ticket.list.${'$'}post"),
            findUsageLines(ticketListTarget, ticketsTypes),
        )
    }

    fun testNonClientMappedAndConditionalTypesAreRejectedWithinBoundedBudget() {
        myFixture.addFileToProject("package.json", """{"dependencies":{"hono":"4.13.23"}}""")
        myFixture.addFileToProject("src/app.ts", """
            import { Hono } from 'hono'
            export const app = new Hono().post('/ticket/list', listTickets)
            export type AppType = typeof app
        """.trimIndent())
        val deepCondition = (1..9).fold("K") { acc, i -> "K extends 'k$i' ? ($acc) : ($acc)" }
        val deepDualAliases = buildString {
            appendLine("type D0<T> = T")
            for (i in 1..10) {
                appendLine("type D$i<T> = T extends 'b$i' ? D${i - 1}<T> : D${i - 1}<T>")
            }
        }.trimEnd()
        val client = myFixture.addFileToProject("src/bad-wrappers.ts", """
            import { hc } from 'hono/client'
            import type { AppType } from './app.js'
            type AppClient = ReturnType<typeof hc<AppType>>

            type Stringify<T> = { [K in keyof T]: string }
            type KeyEcho<T> = { [K in keyof T]: K }
            type WrappedBox<T> = { [K in keyof T]: { value: T[K] } }
            type RenamedKeys<T> = { [K in keyof T as `v1_${'$'}{string & K}`]: T[K] }
            type DropAllKeys<T> = { [K in keyof T as never]: T[K] }
            type ExtractNever<T> = { [K in keyof T as Extract<K, never>]: T[K] }
            type ExcludeSelf<T> = { [K in keyof T as Exclude<K, K>]: T[K] }
            type ExcludeAllProps<T> = { [K in keyof T as Exclude<K, PropertyKey>]: T[K] }
            type ExcludeAny<T> = { [K in keyof T as Exclude<K, any>]: T[K] }
            type OnlyFunctions<T> = { [K in keyof T]: T[K] extends (...args: any[]) => any ? T[K] : never }
            type StripFunctions<T> = { [K in keyof T]: T[K] extends (...args: any[]) => any ? never : T[K] }
            type OnlyStrings<T> = { [K in keyof T]: T[K] extends string ? T[K] : never }
            type OnlyNumberRecord<T> = T extends Record<string, number> ? T : never
            type ExtractReturns<T> = { [K in keyof T]: T[K] extends (...args: any[]) => infer R ? R : never }
            type LoopAlias<U> = LoopAlias<U>
            type LoopWrap<T> = { [K in keyof T]: LoopAlias<T[K]> }
            type LoopCond<U> = U extends object ? LoopCond<U> : never
            type LoopCondWrap<T> = { [K in keyof T]: LoopCond<T[K]> }
            type DeepKeyFanout<T> = { [K in keyof T as $deepCondition]: T[K] }
            $deepDualAliases
            type DeepDualCond<T> = D10<T>

            declare const badStringify: Stringify<AppClient>
            declare const badKeyEcho: KeyEcho<AppClient>
            declare const badBox: WrappedBox<AppClient>
            declare const badRenamed: RenamedKeys<AppClient>
            declare const badDrop: DropAllKeys<AppClient>
            declare const badExtractNever: ExtractNever<AppClient>
            declare const badExcludeSelf: ExcludeSelf<AppClient>
            declare const badExcludeProps: ExcludeAllProps<AppClient>
            declare const badExcludeAny: ExcludeAny<AppClient>
            declare const badOnlyFn: OnlyFunctions<AppClient>
            declare const badStripFn: StripFunctions<AppClient>
            declare const badOnlyStr: OnlyStrings<AppClient>
            declare const badNumRecord: OnlyNumberRecord<AppClient>
            declare const badReturns: ExtractReturns<AppClient>
            declare const badLoop: LoopWrap<AppClient>
            declare const badLoopCond: LoopCondWrap<AppClient>
            declare const budgetKeyFanout: DeepKeyFanout<AppClient>
            declare const budgetDualCond: DeepDualCond<AppClient>

            export async function run() {
                await badStringify.ticket.list.${'$'}post()
                await badKeyEcho.ticket.list.${'$'}post()
                await badBox.ticket.list.${'$'}post()
                await badRenamed.ticket.list.${'$'}post()
                await badDrop.ticket.list.${'$'}post()
                await badExtractNever.ticket.list.${'$'}post()
                await badExcludeSelf.ticket.list.${'$'}post()
                await badExcludeProps.ticket.list.${'$'}post()
                await badExcludeAny.ticket.list.${'$'}post()
                await badOnlyFn.ticket.list.${'$'}post()
                await badStripFn.ticket.list.${'$'}post()
                await badOnlyStr.ticket.list.${'$'}post()
                await badNumRecord.ticket.list.${'$'}post()
                await badReturns.ticket.list.${'$'}post()
                await badLoop.ticket.list.${'$'}post()
                await badLoopCond.ticket.list.${'$'}post()
                await budgetKeyFanout.ticket.list.${'$'}post()
                await budgetDualCond.ticket.list.${'$'}post()
            }
        """.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        for (name in listOf(
            "badStringify",
            "badKeyEcho",
            "badBox",
            "badRenamed",
            "badDrop",
            "badExtractNever",
            "badExcludeSelf",
            "badExcludeProps",
            "badExcludeAny",
            "badOnlyFn",
            "badStripFn",
            "badOnlyStr",
            "badNumRecord",
            "badReturns",
            "badLoop",
            "badLoopCond",
        )) {
            assertEmpty("Expected $name to be rejected", gotoTargets(client, "await $name.ticket.list.${'$'}post()", "${'$'}post"))
        }

        // Exponentially branching synthetic types must fail closed within the node budget quickly.
        val start = System.nanoTime()
        assertEmpty(gotoTargets(client, "await budgetKeyFanout.ticket.list.${'$'}post()", "${'$'}post"))
        assertEmpty(gotoTargets(client, "await budgetDualCond.ticket.list.${'$'}post()", "${'$'}post"))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("Expected bounded type-shape evaluation, took ${elapsedMs}ms", elapsedMs < 2_000)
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
    ) {
        val actual = gotoTargets(file, snippet, token).map { it.containingFile.virtualFile.path to it.textOffset }.toSet()
        val offset = expected.first.text.indexOf(expected.second)
        assertTrue("Missing ${expected.second} in ${expected.first.name}", offset >= 0)
        assertEquals(
            "Unexpected goto targets for '$snippet' at '$token'",
            setOf(expected.first.virtualFile.path to offset),
            actual,
        )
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
