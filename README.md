# Hono Endpoints

[![Build](https://github.com/Darley-Wey/hono-endpoints/actions/workflows/ci.yml/badge.svg)](https://github.com/Darley-Wey/hono-endpoints/actions/workflows/ci.yml)
[![Version](https://img.shields.io/jetbrains/plugin/v/34189.svg)](https://plugins.jetbrains.com/plugin/34189)
[![Downloads](https://img.shields.io/jetbrains/plugin/d/34189.svg)](https://plugins.jetbrains.com/plugin/34189)

English | [简体中文](README.zh-CN.md)

Native [Hono](https://hono.dev/) framework support for the JetBrains **Endpoints** tool window, client-code navigation, editor gutter navigation, and Code Vision inlay hints — no generated OpenAPI files required.

## Features

### Route Discovery & Prefix Composition

- Registers a native **Hono** provider in the built-in **Endpoints** tool window (**View → Tool Windows → Endpoints**).
- Detects Hono automatically from workspace `package.json` dependencies or direct `import` / `require` statements in source-only projects, using cached manifest and word-index probes without scanning routes during availability checks.
- Discovers `get`, `post`, `put`, `patch`, `delete`, `options`, and `head` routes with static string-literal paths.
- Resolves ESM named imports and aliases (`import { Hono as App } from 'hono'`) as well as CommonJS destructuring (`const { Hono: App } = require('hono')`), including TypeScript constructors that resolve directly to class declarations, while rejecting shadowed constructors/requires, unrelated imports, type-only imports, and unsupported default imports.
- Composes static `.basePath()` and `.route()` prefixes across local aliases, method chains, and cross-file nested or repeated mounts, including parent routes registered after `.route(prefix, child)`.
- Navigates directly to each route's path literal while keeping the full method call available for documentation.

### Endpoints Tool Window Panels

- **HTTP Client**: Generates runnable requests using IDE scheme constants and uppercase HTTP methods (`http://localhost:3000/...`), emitting one editable request per registered method.
- **OpenAPI**: Extracts JSDoc `@summary`, `@description`, and `@tag` metadata and converts Hono `:param` and `*` segments into OpenAPI path parameters.
- **Documentation**: Reuses the IDE's native JavaScript/TypeScript Quick Documentation for the route's HTTP method reference (`.get`, `.post`, ...), preserving syntax-highlighted overload signatures, standard JSDoc, and PSI link navigation without handler parsing, custom HTML, or startup warm-up.
- **Client Examples**: Supplies native URL target metadata for the built-in client code examples panel (such as JavaScript Fetch and cURL).

### Client Code Navigation

- **Hono RPC clients**: Use **Go to Declaration** on `$get`–`$head`, `$path`, `$url`, qualified path segments (such as `':id'`), destructured bindings, and type-indexed accesses (`InferRequestType`, `InferResponseType`, `AppClient['users']['$post']`) to jump directly to the matching route literal without adding client gutter icons or extra Endpoints entries.
- **Client provenance & compiled declarations**: Resolves `hc`, `testClient`, `Client`, `ReturnType<typeof hc<AppType>>`, and typed `Proxy`/`AppClient` wrappers across lexical scopes, mapping workspace `.d.ts` declarations back to backend source files via Source Map v3 (`.d.ts.map`) and `package.json` / `tsconfig` resolution (including `exports` wildcard patterns, conditions, `null` exclusions, `extends`, and `${configDir}`), with compiled `.d.ts` schema-based fallback.
- **URL literals & `app.request()`**: Provides **Go to Declaration** and URL variants for HTTP URL literals (such as `fetch`) and direct router `app.request()` calls—matching against the receiver router's live routes, mapping `HEAD` requests to matching `GET` handlers, respecting the last `method` property and trailing spreads, and preferring same-depth routes for trailing template expressions.

### Editor Gutter Navigation & Find Usages

- Displays a globe icon in the editor gutter on Hono constructors, `.route()` mounts, `.basePath()` prefixes, and HTTP route methods.
- **Find Usages**: Matches concrete request paths against static, parameterized (`:id`, regex constraints, optional parameters), and wildcard (`*`) routes with HTTP-method scoping across HTTP Client files, `fetch` URL literals, `app.request()` calls, and indexed Hono RPC client references (including test files), from both the editor gutter and the Endpoints tool window.
- **Generate Request in HTTP Client**: Generates requests for the exact HTTP methods registered at the selected path and mount (for example, the globe on `.route('/mirror', inventory)` generates `POST /mirror` and `OPTIONS /mirror`).
- **Copy Path**: Copies the selected node's resolved URL(s) to the clipboard.
- **Show All Endpoints**: Opens the **Endpoints** tool window filtered to the current module and the Hono framework.
- **Go to Parent Context**: Jumps to enclosing `.basePath()` or `.route()` declarations.

### Code Vision Parent Hints & Localization

- Shows resolved URLs above static Hono routers and route paths in a chain (with `/` on the root router).
- Multiple mount paths share a shortened label such as `/.../items/:id` marked with `▾`; clicking opens a chooser showing each full URL, file, and line number so you can step up through enclosing `.basePath()` and `.route()` prefixes to the root declaration.
- Toggle hints under **Settings → Editor → Inlay Hints → Code Vision** (**Hono parent contexts**).
- Localized in **English** and **Simplified Chinese (简体中文)** for navigation menus, Code Vision settings, and diagnostic notifications.

### Performance & Indexing Scope

- Indexes single-file Hono route candidates with `HonoRouteIndex` and candidate RPC terminal members with `HonoClientIndex` (including test files for Find Usages) via persistent `FileBasedIndex` extensions so scans only inspect indexed hits.
- Caches a single shared route and mount graph across Endpoints, gutter, navigation, and Code Vision until JavaScript/TypeScript PSI, JavaScript/TypeScript or module-resolution config VFS content (`tsconfig*.json`, `jsconfig*.json`, `package.json`), project roots, VFS structure, or indexing state changes, and defers analysis during dumb mode. A separate `HonoDeclarationCacheTracker` tracks manifests, `tsconfig`/`jsconfig`, `.map` source maps, and in-place `node_modules` declaration updates without invalidating `routeGraph`.
- Scans project content files while excluding `node_modules`, dependency-only roots, explicitly excluded directories, and test sources (IDE-marked Test Sources roots, `*.test.*`, `*.spec.*`, `__tests__/`, and top-level `test/` and `tests/` directories), without rejecting project files that also belong to TypeScript library roots.

## Supported Syntax Example

```ts
import { Hono as App } from 'hono'

const users = new App()
  .get('/', listUsers)
  .post('/', createUser)
  .get('/:id', getUser)

const app = new App()
  .basePath('/api/v1')
  .route('/users', users)
```

CommonJS destructuring is also supported:

```js
const { Hono: App } = require('hono')

const legacy = new App()
legacy.get('/health', checkHealth)
```

## Limitations & Semantics

- **Static route graph**: Analysis models Hono's static routing structure rather than executing code. `.route(prefix, child)` copies the child's routes registered up to that call and does not apply the child prefix to later parent routes. `.basePath()` creates a prefixed view sharing the same route table, so only subsequent registrations on that view inherit the prefix.
- **Unresolved patterns**: Dynamic prefixes, unresolved router references, external `mount()`, `all()` / `on()` expansion, constant path expression evaluation, and validator/schema metadata (such as `zValidator`) are not yet implemented and remain unresolved rather than guessed.
- **Documentation behavior**: Each Endpoints documentation target uses public IntelliJ Platform documentation APIs with PSI smart pointers and cancellable read actions to resolve the route's HTTP method reference with its own call-site context. Pending requests follow source edits and become invalid when deleted; normal editor hover requests remain with the IDE.
- **Graph assembly**: Per-file candidate extraction is persisted incrementally by `FileBasedIndex`, while cross-file route graph assembly is still cached at project granularity on JavaScript/TypeScript PSI or VFS changes. Unsaved in-memory edits limited to `tsconfig*.json`, `jsconfig*.json`, or `package.json` do not invalidate the cached graph until saved (or updated on disk) or until a JavaScript/TypeScript file, project root, VFS structure, or index state changes.

## Troubleshooting Missing Routes

If an expected route file does not appear in the **Endpoints** tool window, open the file in the editor and run **Find Action → Copy Hono File Diagnostics**.

The command runs read-only in the background and copies a diagnostic report containing index flags, direct file-analysis route counts, project-model route counts, constructor PSI kinds, resolve-result types, import provenance, local binding kinds, and navigation target offsets. It does **not** copy source code, handler bodies, or route path strings (review the file path before sharing).

| Diagnostic result | Likely cause |
| --- | --- |
| `File analysis routes > 0`, `Project model routes in file = 0` | File discovery scope, project content roots, excluded directories, or caching |
| Both route counts are `0` | Constructor/import resolution or unsupported route syntax |
| Both counts are positive, tool window is empty | Active Endpoints tool window filters or framework selection |

## Architecture

Hono analysis is decoupled from the JetBrains Endpoints and editor adapters:

```text
JavaScript / TypeScript PSI
          ↓
    HonoProjectScanner
          ↓
   route & mount model
          ↓
     HonoProjectModel
       ↙          ↘
Endpoints window   Editor gutter & Code Vision
```

Source layout under `src/main/kotlin/io/github/darleywey/honoendpoints/`:

- `framework/` — Hono symbol definitions, path utilities, and lightweight framework detection
- `analysis/` — PSI constructor/router resolution, Hono RPC client and `AppType` resolution, compiled declaration/source-map lookup, route graph building, and indexing/scanning
- `model/` — IDE-independent endpoint, route graph, and mount index data models
- `project/` — Project-level caching and modification-tracker invalidation
- `endpoints/` — JetBrains Endpoints provider, HTTP Client URL targets, URL resolver, `app.request()` references, RPC Go to Declaration, OpenAPI metadata, and public native documentation adapter
- `gutter/` — Editor gutter line markers, navigation actions, Code Vision parent hints, and Find Usages searcher
- `diagnostics/` — Read-only file indexing and PSI diagnostics action

Future `zValidator`, OpenAPI, or schema contributors should enrich the route model rather than replacing static PSI route discovery as the source of truth.

## Compatibility & Installation

- **IDE**: WebStorm `2026.2+` (and other JetBrains IDEs with the JavaScript and Endpoints plugins enabled, such as IntelliJ IDEA Ultimate)
- **Plugin ID**: `io.github.darleywey.hono-endpoints`

Install directly from [JetBrains Marketplace](https://plugins.jetbrains.com/plugin/34189-hono-endpoints):

1. Open **Settings → Plugins → Marketplace** in your IDE.
2. Search for **Hono Endpoints** and click **Install**.

You can also download verified plugin ZIP archives from [GitHub Releases](https://github.com/Darley-Wey/hono-endpoints/releases) and install via **Settings → Plugins → ⚙️ → Install Plugin from Disk...**, or build locally with `./gradlew buildPlugin`.

## Development

### Requirements

- **JDK 25**
- **Gradle 9.7+** (wrapper included: `./gradlew`)
- **Node.js 22+** (for running the Hono smoke example runtime tests)

The project targets WebStorm `2026.2.0.1`, uses IntelliJ Platform Gradle Plugin `2.18.1` with Gradle Changelog Plugin `2.5.0`, and compiles Kotlin `2.4.0` to JVM 25 using the IDE's bundled Kotlin standard library.

### Common Commands

```bash
# Run Kotlin unit and WebStorm PSI/integration tests
./gradlew test

# Run tests against a locally installed IDE instead of downloading the default SDK
./gradlew test -PlocalIdePath=/path/to/WebStorm.app

# Launch a sandboxed WebStorm instance with the plugin installed
./gradlew runIde

# Build the installable plugin ZIP in build/distributions/
./gradlew buildPlugin

# Verify IDE compatibility and Gradle plugin configuration
./gradlew verifyPlugin verifyPluginProjectConfiguration
```

### Smoke Example & Integration Tests

The WebStorm integration test suite and the Node.js Hono runtime test suite share [`examples/smoke/`](examples/smoke/README.md) (including runnable `fetch`, `hc`, typed `AppClient` Proxy, and `testClient`/`app.request()` client examples) and its route expectations (`examples/smoke/expected-routes.json`).

```bash
# Run the WebStorm smoke integration suite
./gradlew test --tests '*SmokeExampleIntegrationTest'

# Exercise the same routes directly against Hono in Node.js
cd examples/smoke
npm ci --ignore-scripts
npm test
```

## Release Automation

Pushing a stable version tag such as `v1.1.0` triggers CI to run tests, build the plugin ZIP, and verify compatibility against WebStorm `2026.2.2`. The tag must match `pluginVersion` in `gradle.properties`, and [CHANGELOG.md](CHANGELOG.md) must include a matching `## [<version>]` section (which is automatically rendered to HTML for `<change-notes>` in `plugin.xml`).

After verification succeeds, two independent publishing jobs run:

- **GitHub Release**: Creates a release with generated notes and attaches the verified ZIP using the workflow's built-in `GITHUB_TOKEN`.
- **JetBrains Marketplace**: Publishes the exact verified ZIP to the default channel using the `PUBLISH_TOKEN` repository secret (configured under GitHub **Settings → Secrets and variables → Actions**).

```bash
git tag v1.1.0
git push origin v1.1.0
```

Monitor progress in **Actions → CI**; verification and test reports are uploaded as run artifacts. If only one publishing job fails, rerun just the failed job after fixing its cause—do not rerun a successful Marketplace upload for the same version.

See [CHANGELOG.md](CHANGELOG.md) for the full release history.

## Roadmap

- Evaluate constant path expressions
- Expand `all()` and `on()` route registrations
- Add file-level caches and incremental graph updates
- Add request metadata contributors for `zValidator` and Standard Schema validators

## License

[Apache-2.0](LICENSE)
