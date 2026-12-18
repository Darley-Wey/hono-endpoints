<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# Hono Endpoints Changelog

## [Unreleased]

## [1.1.1] - 2026-12-18

### Fixed

- Resolve Hono RPC clients wrapped in homomorphic mapped types and conditional type aliases (such as `NarrowClient<AppClient>`, `DeepReadonly<AppClient>`, `Exclude`/`Extract` key filters, and inline mapped types) via a bounded `HonoClientTypeShapeResolver` while rejecting non-client transformations and non-productive type cycles.
- Allow self-recursive type aliases to resolve cleanly in `HonoClientResolver.unwrapTypeDeclaration` without triggering false cycle hits or bypassing export caching.
- Support TypeScript inline `import("hono/...").HonoBase` / `import("hono/types").MergeSchemaPath` declarations (emitted by `tsc`) in type-only symbol checks (`HonoConstructorResolver`) and `.d.ts` schema-based fallback disambiguation (`HonoAppTypeResolver`), with bounded node traversal.

## [1.1.0] - 2026-12-17

### Added

- Hono RPC client navigation (`HonoClientGotoDeclarationHandler`) and persistent terminal-member index (`HonoClientIndex`) for `$get`–`$head`, `$path`, and `$url` across reference, indexed, type-indexed (`InferRequestType`, `InferResponseType`, `AppClient['users']['$post']`), and destructuring accesses without adding client gutter markers or extra Endpoints entries.
- `AppType` and client provenance resolution (`HonoClientResolver`, `HonoAppTypeResolver`) supporting `hc`, `testClient`, `Client`, `ReturnType<typeof hc<AppType>>`, and typed `Proxy`/`AppClient` wrappers with lexical scoping, cycle/depth guards, and compiled `.d.ts` schema-based fallback.
- URL resolver (`HonoUrlResolverFactory`) and `app.request()` reference contributor (`HonoRequestReferenceContributor`) for Go to Declaration and URL variants on HTTP URL literals (such as `fetch`) and direct router `request()` calls, with Hono optional-parameter, wildcard-depth, and bounded regex matching (`HonoUrlPattern`) plus same-depth preference for trailing template expressions.
- Compiled declaration-to-source mapping (`HonoDeclarationSourceResolver`, `HonoDeclarationSourceMap`, `HonoPackageResolver`) using Source Map v3 (`.d.ts.map`) and bounded `package.json` (`exports` including single-wildcard patterns, conditions, and `null` exclusions) and `tsconfig` (including `extends` and `${configDir}`) resolution to jump from workspace `.d.ts` files back to backend source files.
- Dynamic endpoint usage handler (`HonoDynamicEndpointUsagesHandlerFactory`) and extended `Find Usages` (`HonoPathUsageSearcher`) covering HTTP Client requests, `fetch` URL literals, `app.request()` calls, and indexed Hono RPC client usages (including test files), with HTTP-method scoping and `ReadAction`/validity/dumb-mode guards.
- Light and dark 40×40 plugin icons (`pluginIcon.svg`, `pluginIcon_dark.svg`).
- Runnable `fetch`, `hc`, typed `AppClient` Proxy (with pre-emitted `types/app-client.d.ts`), and `testClient`/`app.request()` client examples under `examples/smoke/` with Node.js runtime tests and IDE end-to-end integration tests.

### Changed

- Consolidate top-level JS/TS export, import, and namespace lookup helpers (`HonoModuleSymbolResolver`) with `SymbolKind` and declaration-preferring `.js`/`.d.ts` module resolution.
- Extend `HonoRouteGraph` and `HonoMountIndex` with descendant route expansion, directory-scoped root router queries, and declaration-target checks.
- Split package-manifest, `tsconfig`/`jsconfig`, source-map, and in-place `node_modules` declaration invalidation into `HonoDeclarationCacheTracker` so editing `.map` files or updating metadata does not invalidate the cached `routeGraph`.

### Fixed

- Fix `sourceExportName` semantics for default re-exports when resolving module symbols.
- Scope direct `app.request()` navigation and usage searches to the receiver router's live routes, matching relative to that router before expanding mounts captured for each registration.
- Navigate `HEAD` requests to the matching `GET` handler (matching Hono's runtime dispatch) and honor the last `method` property as well as subsequent object spreads in `app.request()` init objects.
- Respect `package.json` `exports` boundaries with explicit-entry and `null`-exclusion precedence over wildcard patterns (avoiding fallback to unexported entries when `exports` is present).

## [1.0.3] - 2026-12-16

### Added

- Persistent `FileBasedIndex` (`HonoRouteIndex`) indexing single-file Hono route candidates and exports (skipping `node_modules`, `.d.ts`/`.d.mts`/`.d.cts` declarations, test filenames, type-only exports, and `hono/*` re-exports) so project scans only inspect indexed hits.
- Automatic exclusion of test sources from route and mount discovery (IDE-marked Test Sources roots, `*.test.*`, `*.spec.*`, `__tests__/`, and top-level `test/` and `tests/` directories under each content root), preserving nested paths such as `src/routes/test/` and keeping **Find Usages** scoped to include test clients.
- Resolution support for `export { app as default }` routers as well as cross-package `tsconfig.json` `paths` and `package.json` `imports` exact aliases (including conditional target maps) pointing to default-exported routers.
- `Test file` and `Indexed by Hono route index` fields in **Copy Hono File Diagnostics**.

### Changed

- Precompute smart-pointer-backed gutter menu snapshots during slow line-marker collection so clicking the editor globe icon opens immediately on the EDT when current, with request-ID superseding and request coalescing for background refreshes.
- Unify route and mount caching into a single shared project `HonoRouteGraph` invalidated by JavaScript/TypeScript PSI, a lock-free `VFS_CHANGES` tracker for non-test JS/TS sources and saved or on-disk module-resolution configs (`tsconfig*.json`, `jsconfig*.json`, `package.json`), project roots, VFS structure, and indexing state.
- Narrow non-relative default-import resolution using directory-first `index.*` lookups with a cached `"index"` string pre-filter.
- Restrict CI `push` workflow runs to `main` and `v*` version tags while keeping `pull_request` checks enabled.

### Fixed

- Show dumb-mode notifications instead of doing nothing when invoking gutter navigation or parent-context navigation while indexing is in progress.

## [1.0.2] - 2026-12-12

### Added

- Editor gutter navigation menu (globe icon) on Hono constructors, `.route()` mounts, `.basePath()` prefixes, and HTTP route methods with Find Usages, HTTP Client request generation, Copy Path, Open in Endpoints, and Go to Parent Context actions.
- Code Vision inlay hints above static Hono routes and routers displaying resolved URLs (with shortened labels for multi-mount routes) and click-to-navigate parent context selection, configurable under **Editor | Inlay Hints | Code Vision**.
- Mount-aware route indexing for editor navigation, URL targets, and diagnostics across nested and repeated `.route()` and `.basePath()` prefixes.
- Parameterized (`:param`, regex constraints, optional parameters) and wildcard (`*`) route matching in Find Usages.
- Simplified Chinese (`zh_CN`) UI localization alongside English for navigation menus, Code Vision settings, and diagnostics.

### Changed

- Generate one editable HTTP Client request per HTTP method registered at the selected path and mount.

### Fixed

- Navigate to parent route contexts using PSI smart pointers so navigation remains valid across document edits.
- Avoid deprecated `EndpointsProvider` compatibility bridge methods.

## [1.0.1] - 2026-09-13

### Changed

- Replace internal IntelliJ documentation API delegation with public platform documentation and link-handler APIs, keeping per-route call-site context isolated via PSI smart pointers and cancellable read actions.
- Read diagnostic plugin version information from standard JAR `Implementation-Version` metadata.

### Fixed

- Refresh the Endpoints tool window using the same PSI, project-root, VFS, and indexing trackers as the project route cache.
- Treat only real `import` and `require` Hono specifiers as source-only framework availability evidence.
- Count `.route()` mounts by provenance in file diagnostics, including root mounts such as `.route('/', child)`.

## [1.0.0] - 2026-09-10

### Added

- First public release of Hono Endpoints for WebStorm 2026.2 and later.
- Static discovery of Hono HTTP routes (`get`, `post`, `put`, `patch`, `delete`, `options`, `head`), including ESM and CommonJS aliases, method chains, `basePath()`, and local or cross-file `.route()` mounts.
- Source navigation to route path literals plus HTTP Client, OpenAPI (with JSDoc tags and path parameters), native JavaScript/TypeScript Quick Documentation, and client-examples Endpoints panels.
- Read-only **Copy Hono File Diagnostics** action for troubleshooting route discovery and indexing scope.

[Unreleased]: https://github.com/Darley-Wey/hono-endpoints/compare/v1.1.1...HEAD
[1.1.1]: https://github.com/Darley-Wey/hono-endpoints/compare/v1.1.0...v1.1.1
[1.1.0]: https://github.com/Darley-Wey/hono-endpoints/compare/v1.0.3...v1.1.0
[1.0.3]: https://github.com/Darley-Wey/hono-endpoints/compare/v1.0.2...v1.0.3
[1.0.2]: https://github.com/Darley-Wey/hono-endpoints/compare/v1.0.1...v1.0.2
[1.0.1]: https://github.com/Darley-Wey/hono-endpoints/compare/v1.0.0...v1.0.1
[1.0.0]: https://github.com/Darley-Wey/hono-endpoints/commits/v1.0.0
