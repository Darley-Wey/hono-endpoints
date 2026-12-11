# Hono Endpoints

JetBrains IDE support for discovering and navigating [Hono](https://hono.dev/) routes in the built-in **Endpoints** tool window.

> Early development. The goal is first-class Hono framework support in WebStorm without requiring generated OpenAPI files.

## Current bootstrap

The plugin is implemented in Kotlin and keeps Hono analysis separate from the JetBrains adapter:

- Registers a native `Hono` provider in the built-in Endpoints tool window
- Uses cached manifest and word-index probes for provider availability, without scanning routes in `getStatus()`
- Recognizes Hono dependencies in workspace `package.json` files and direct imports in source-only projects
- Discovers `get`, `post`, `put`, `patch`, `delete`, `options`, and `head` with static string-literal paths
- Resolves named Hono imports and aliases through JavaScript/TypeScript PSI, including `import { Hono as App }`
- Recovers scoped value-import bindings when TypeScript resolves a constructor directly to its class declaration, with or without import provenance
- Navigates to each route's path string and keeps the complete call for documentation
- Supports CommonJS destructuring, including `const { Hono: App } = require('hono')`, while rejecting shadowed `require` calls
- Rejects shadowed constructors, unrelated imports, type-only imports, and unsupported default imports
- Supports local router aliases, method chains, and parent routes after `.route(prefix, child)`
- Composes static `basePath()` and `.route()` prefixes, including nested and repeated mounts across files
- Adds a globe at Hono constructors, `.route()` mounts, `.basePath()` prefixes, and HTTP methods. Find Usages matches concrete requests for parameterized and wildcard paths. Copy Path uses the selected node’s URLs. HTTP Client generates requests for methods registered at that exact path in the selected mount. For example, the globe on `.route('/mirror', inventory)` generates `POST /mirror` and `OPTIONS /mirror`. The menu also opens the module’s Endpoints window and offers parent navigation in English and Simplified Chinese.
- Shows the complete URL above each static path in a chain, including on the root router. Click to navigate through the enclosing `.basePath()` and `.route()` prefixes to the root declaration. The root displays `/`. As in the Python plugin, multiple URLs share a shortened label such as `/.../items/:id`. A `▾` marks a choice of parent locations. Each row shows the complete URL, file, and line. Toggle the hints under **Editor → Inlay Hints → Code Vision**.
- Supplies HTTP Client, OpenAPI, and documentation side-panel data from `EndpointsUrlTargetProvider`
- HTTP Client uses SDK scheme constants and uppercase methods so the built-in request tab can generate a runnable request
- OpenAPI extracts JSDoc `@summary` / `@description` / `@tag` and converts Hono `:id` and `*` segments into path parameters
- Documentation uses the IDE's native JS/TS Quick Documentation component for syntax-highlighted signatures, standard JSDoc, and source navigation
- Documentation returns the route's HTTP method reference (`.get`, `.post`, ...) to native Quick Documentation, the same target the editor hover uses on the method; no handler resolution, custom HTML, or signature rewriting
- Caches project results until PSI, project roots, file structure, or indexing state changes
- Excludes dependency and explicitly excluded sources, but keeps project files also indexed as TypeScript library roots
- Defers analysis during indexing

Example currently supported:

```ts
import { Hono as App } from 'hono'

const app = new App()
  .get('/users', listUsers)
  .post('/users', createUser)

app.get('/users/:id', getUser)
```

### Current limitations

This is a static route graph, not a runtime interpreter. `route(prefix, child)` copies the child's routes as they exist at that call and does not apply the child prefix to later parent routes. `basePath()` creates a new view that shares the same route table, so only later registrations on that view receive the prefix.

Dynamic prefixes, unresolved routers, and external `mount()` remain unresolved rather than guessed. `all()` / `on()` discovery, constant evaluation, and validator/schema metadata are not implemented. Caching is project-wide; file-level incremental analysis is a later milestone.

The Documentation tab uses native JS/TS documentation for the route's HTTP method (`.get`, `.post`). Each Endpoints documentation target keeps smart pointers to the method reference and its original identifier. A cancellable asynchronous read resolves the method and passes its own call-site context to the registered native language providers, which generate the content and select the call signature. The plugin returns that content unchanged and resolves its PSI links through the native providers. Pending requests follow source edits and become invalid when their call is deleted. Editor requests with existing context stay with the IDE. The adapter uses public APIs, does not resolve handlers or reformat signatures, and performs no startup warming. No OpenAPI middleware is required. Route-level OpenAPI tags do not replace the route call's documentation target.

## Architecture

```text
JavaScript / TypeScript PSI
          ↓
    HonoProjectScanner
          ↓
       route model
          ↓
    HonoProjectModel
          ↓
 HonoEndpointsProvider
          ↓
   Endpoints tool window
```

Source lives under `src/main/kotlin/io/github/darleywey/honoendpoints/`:

- `analysis/`: source discovery and semantic router resolution
- `framework/`: Hono symbols and cheap framework detection
- `model/`: endpoint data classes, independent of the Endpoints API
- `project/`: project cache and invalidation
- `endpoints/`: presentation and navigation adapter
- `diagnostics/`: read-only file indexing and PSI diagnostics

Future `zValidator`, OpenAPI, or schema support should enrich the route model rather than becoming the source of truth for route discovery.

## Next milestones

- Evaluate constant path expressions
- Add `all()` and `on()` endpoint expansion
- Add file-level caches and incremental graph updates
- Add request metadata contributors for `zValidator` and Standard Schema validators

## Development

Requirements:

- JDK 25
- Gradle 9.7+

The project targets WebStorm `2026.2.0.1`, uses IntelliJ Platform Gradle Plugin `2.18.1`, and compiles Kotlin `2.4.0` to JVM 25. The plugin uses the IDE's bundled Kotlin standard library rather than shipping another copy.

Run the JUnit tests, including real WebStorm JavaScript/TypeScript PSI fixtures:

```bash
./gradlew test
```

Build the installable plugin ZIP in `build/distributions/`:

```bash
./gradlew buildPlugin
```

Launch the development IDE:

```bash
./gradlew runIde
```

Tests cover ESM/CommonJS import aliases, class-target reference results, nested shadowing, composed `basePath()` and `.route()` prefixes, source navigation targets, cache reuse and invalidation, file creation/deletion, excluded roots, library/content overlaps, source-only projects, and recovery after indexing. Provider integration tests check content-only projects without source roots, SDK scope filters, real PSI references seeded with class-target results in the SDK's JavaScript resolution cache, and navigation offsets anchored to path-literal PSI elements. Documentation tests verify native-panel selection, exact HTTP method reference PSI and offsets, independence from handler shapes, and separation from path navigation and OpenAPI metadata.

The WebStorm integration suite and the Hono runtime suite share the example project and its route expectations. Run `./gradlew test --tests '*SmokeExampleIntegrationTest'` from the repository root, or open the example in WebStorm for the navigation and side-panel walkthrough. [Example and test commands](examples/smoke/README.md)

To test against an installed IDE instead of downloading the default SDK:

```bash
./gradlew test -PlocalIdePath=/path/to/WebStorm.app
```

## Release automation

Pushing a stable version tag such as `v1.0.0` runs tests, builds the ZIP, and verifies it against WebStorm `2026.2.2`. The tag must match `pluginVersion` in `gradle.properties`. Only successful verification enables the two independent publishing jobs:

- GitHub Release: creates a release with generated notes and uploads the verified ZIP. Uses the workflow's built-in GitHub token.
- JetBrains Marketplace: uploads the same verified ZIP to the default channel using the `PUBLISH_TOKEN` repository secret. It does not rebuild or sign a different archive. Marketplace approval may still be required.

Create a Marketplace access token for the account with permission to update this plugin, then add it in GitHub **Settings → Secrets and variables → Actions → New repository secret**, named `PUBLISH_TOKEN`. Never commit the token.

Marketplace requires the first plugin upload through its website to create the plugin listing. For the first release, download the ZIP from GitHub Release and upload it manually to Marketplace. The Marketplace job will fail until the listing and token are ready; this does not prevent the GitHub Release. Do not rerun the Marketplace upload for a version already uploaded manually. Subsequent version tags publish to both destinations automatically.

After committing and pushing the release changes (including the Gradle wrapper and workflow), publish a matching tag:

```bash
git tag v1.0.0
git push origin v1.0.0
```

Follow progress in **Actions → CI**. Verification reports remain available in the run's artifacts. If just one publishing job fails, rerun that failed job after fixing its cause; do not rerun a successful Marketplace upload for the same version. GitHub Release retries replace the ZIP attached to the existing tag.

## Troubleshooting missing routes

Project files can also belong to JavaScript/TypeScript library roots. Discovery uses the project **content** scope and does not reject a file just because it has a library flag. Explicitly excluded directories, dependency-only roots, and `node_modules` remain excluded.

If an expected file is still missing, open it in the editor and use **Find Action → Copy Hono File Diagnostics**. The command copies its index flags, direct-analysis count, project-model count, constructor PSI kinds, resolve-result types, import provenance, local binding kinds, and navigation targets (method, PSI class, and source text-range offsets) to the clipboard. It runs read-only in the background and does not copy source text, handler bodies, or route strings. The report includes the file path, so review it before sharing.

A `TypeScriptClassImpl` constructor target is supported: the analyzer recovers the original value-import binding through the SDK's lexical scope resolver. A class name or a same-name import elsewhere in the file is not sufficient evidence.

- `File analysis routes > 0`, `Project model routes in file = 0`: investigate file discovery, roots, exclusions, or caching.
- Both counts are `0`: inspect the constructor resolution details and whether the route syntax is supported.
- Both counts are positive but the tool window is empty: check the active Endpoints filters or adapter/UI behavior.

## License

Apache-2.0
