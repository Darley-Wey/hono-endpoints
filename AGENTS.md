# Repository Guidelines

## Project structure

Hono Endpoints is a Kotlin plugin for WebStorm’s Endpoints tool window. Under `src/main/kotlin/io/github/darleywey/honoendpoints/`, `framework/` detects Hono and `analysis/` discovers routes from JavaScript and TypeScript PSI. Keep the route graph in `model/` and its project cache in `project/`. Put tool window integration in `endpoints/` and editor gutter actions and hints in `gutter/`.

Under `src/main/resources/`, register extensions in `META-INF/plugin.xml`, store icons in `icons/`, and add UI strings to both the English and Simplified Chinese bundles in `messages/`. Kotlin tests mirror the source packages under `src/test/kotlin/`.

## Development commands

Use JDK 25 and the checked-in Gradle wrapper. Run Gradle commands from the repository root.

- `./gradlew runIde` launches a sandboxed WebStorm. Open `examples/smoke/` there to try route navigation.
- `./gradlew test` runs the Kotlin unit and IDE integration tests.
- `./gradlew buildPlugin` writes the installable ZIP to `build/distributions/`.
- `./gradlew verifyPlugin verifyPluginProjectConfiguration` checks IDE compatibility and Gradle plugin configuration.
- From `examples/smoke/`, run `npm ci --ignore-scripts` followed by `npm test` to exercise the routes against Hono. CI uses Node.js 22.

## Coding style

Use four-space indentation in Kotlin, `PascalCase` for types and their filenames, and `lowerCamelCase` for functions and properties. Follow the surrounding use of trailing commas in multiline declarations. The JavaScript and TypeScript examples use two-space indentation and single-quoted strings.

## Testing guidelines

Kotlin tests run under JUnit 4. Use `TestCase` for pure logic and `BasePlatformTestCase` for tests that need IDE fixtures. Name suites `*Test.kt` and methods after the behavior, such as `testPreservesRootAndTrailingSlash`. To run one suite, use `./gradlew test --tests '*HonoRouteGraphTest'`.

When changing the smoke app’s routes, update `examples/smoke/expected-routes.json` and run both suites. The IDE tests check discovered endpoints and the Node.js tests check runtime responses against the same expectations. CI enforces passing checks without a numeric coverage threshold.

## Commits and pull requests

Use a lowercase prefix and an imperative subject, as in `fix: navigate endpoints to their path literals`. Other common prefixes include `feat:`, `docs:`, and `ci:`. Describe the behavior change and the checks you ran in the PR. Link a related issue when available and include a screenshot when it helps reviewers assess a visible IDE change.
