# Hono Endpoints integration example

Open this directory as a project in WebStorm with Hono Endpoints installed. The TypeScript application mounts an ES module twice, under `/child/v1/items` and `/mirror`, and mounts a CommonJS router at `/`. The 18 expected method/path pairs are grouped by their source file. Each value is the expected HTTP status. [Route expectations](expected-routes.json)

## Run the tests

From this directory, use Node.js 22.18 or later to exercise the actual Hono application in memory.

```bash
npm ci --ignore-scripts
npm test
```

From the repository root, run the same example through the plugin in a WebStorm test sandbox.

```bash
./gradlew test --tests '*SmokeExampleIntegrationTest'
```

The Gradle task copies the example into the sandbox with the matching Hono npm distribution and its real TypeScript declarations. Gradle resolves that test dependency from Maven Central. The full `./gradlew test` suite includes these checks. Edits made by the tests affect the sandbox copy.

## Verify in WebStorm

After installing the npm dependency and letting indexing finish, open **View → Tool Windows → Endpoints** and select the **Hono** framework.

| Feature | Check |
| --- | --- |
| Discovery and source navigation | Double-click either mounted `GET …/:id` row. Both open the same `'/:id'` in `routes/items.mjs`. `GET /hono-smoke/cjs` opens `app.cjs`. |
| HTTP Client and Find Usages | The globe beside `.post('/'…)` in `routes/items.mjs` generates `POST /mirror`. On `.get('/:id'…)`, choose `/mirror/:id` under **Find Usages** to find `GET /mirror/42` in `requests.http`. The `/mirror/files/*` search finds `GET /mirror/files/docs/readme`. |
| Endpoints filter | **Show All Endpoints of …** opens Endpoints for the current module and Hono framework. |
| OpenAPI | Select `GET /mirror/:id`. Expect `/mirror/{id}`, a required path parameter, the summary **Look up an item**, and the **Inventory** tag. The wildcard route exposes `/mirror/files/{*}`. |
| Documentation and client examples | Compare the Documentation tab with Quick Documentation on the HTTP method in the editor. Select `POST /mirror` and inspect the JavaScript Fetch and cURL examples. |
| Parent navigation | Click `▾ /.../:id` above `'/:id'` in `routes/items.mjs`. The chooser lists `/child/v1/items/:id` and `/mirror/:id`. Select the first to open `'/items'` in `app.ts`. Its `/child/v1/items` hint jumps to `basePath('/v1')`. The `/child/v1` hint there jumps to `route('/child', child)`. |
| Root chain and router globes | In `app.ts`, the root `app` displays `/`. Each chained mount and HTTP method shows its path, including `/` for `route('/', legacy)`. The `/mirror` hint takes you to the root declaration. The globe on `route('/mirror', inventory)` searches, copies, or generates HTTP requests for `/mirror`. |
| Localization | With Simplified Chinese selected in the IDE, look for the chooser title **选择导航上下文**, the globe action **转到父上下文**, and **在 HTTP 客户端中生成请求: POST /mirror**. |
| Cache refresh | Remove the `.route('/mirror', inventory)` line. Its seven rows disappear. The hint above `'/:id'` displays `/child/v1/items/:id` and opens `'/items'` directly. Undo the edit to restore both choices. |
| Diagnostics | With `routes/items.mjs` active, run **Copy Hono File Diagnostics**. Expect 7 file-analysis routes, 14 project routes in the file, and 14 mounted routes. |
| Client code navigation | Open `clients/fetch-client.ts`, `clients/hc-client.ts`, `clients/proxy-client.ts` (backed by the pre-emitted `types/app-client.d.ts`), and `clients/testing-client.ts`. Go to Declaration on URL literals, `$get`..`$options`/`$path`/`$url`, qualified segments like `':id'`, and `InferRequestType`/`InferResponseType` opens the matching route literal without adding client gutter icons or extra Endpoints entries. Running **Find Usages** on `GET /mirror/:id` from either the gutter or Endpoints finds hits across `requests.http`, the client files, and `runtime.test.mjs`, excluding `/child/v1/items/:id`, `callShadowedHc`, and `fakeClient.request`. |

Hono 4 handles a HEAD request by running its GET route and discarding the body. The runtime suite checks this on `/mirror/42`. A late registration on `child` returns 404 through the earlier mount. The IDE suite also loads a separate JavaScript fixture for explicit `.head()`, dynamic paths, shadowed constructors, and unsupported registrations. [Runtime tests](runtime.test.mjs) · [Static analysis cases](cases/static-analysis.js.fixture)
