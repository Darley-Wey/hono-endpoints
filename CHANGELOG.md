<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# Hono Endpoints Changelog

## [Unreleased]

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

[Unreleased]: https://github.com/Darley-Wey/hono-endpoints/compare/v1.0.2...HEAD
[1.0.2]: https://github.com/Darley-Wey/hono-endpoints/compare/v1.0.1...v1.0.2
[1.0.1]: https://github.com/Darley-Wey/hono-endpoints/compare/v1.0.0...v1.0.1
[1.0.0]: https://github.com/Darley-Wey/hono-endpoints/commits/v1.0.0
