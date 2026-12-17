# Hono Endpoints

[![Build](https://github.com/Darley-Wey/hono-endpoints/actions/workflows/ci.yml/badge.svg)](https://github.com/Darley-Wey/hono-endpoints/actions/workflows/ci.yml)
[![Version](https://img.shields.io/jetbrains/plugin/v/34189.svg)](https://plugins.jetbrains.com/plugin/34189)
[![Downloads](https://img.shields.io/jetbrains/plugin/d/34189.svg)](https://plugins.jetbrains.com/plugin/34189)

[English](README.md) | 简体中文

为 JetBrains IDE 提供原生 [Hono](https://hono.dev/) 框架支持，涵盖内置 **Endpoints（端点）** 工具窗口、客户端代码跳转、编辑器装订线导航和 Code Vision 内嵌提示，无需生成 OpenAPI 文件即可发现和导航路由。

## 核心功能

### 路由发现与前缀组合

- 在内置 **Endpoints** 工具窗口（**视图 → 工具窗口 → Endpoints**）中注册原生的 **Hono** 提供程序。
- 自动识别工作区 `package.json` 中的 `hono` 依赖，以及纯源码项目中的直接 `import` / `require` 引入；可用性检测仅使用缓存的清单与词索引探针，不在状态检查阶段扫描路由。
- 支持发现使用静态字符串字面量路径的 `get`、`post`、`put`、`patch`、`delete`、`options` 和 `head` 路由。
- 通过 JavaScript/TypeScript PSI 解析 ESM 具名导入与别名（如 `import { Hono as App } from 'hono'`）以及 CommonJS 解构（如 `const { Hono: App } = require('hono')`），兼容 TypeScript 将构造函数直接解析到类声明的场景，同时拒绝被遮蔽的构造函数/`require`、无关导入、纯类型导入及不支持的默认导入。
- 支持组合静态 `.basePath()` 与 `.route()` 前缀，覆盖本地路由别名、链式调用、跨文件嵌套或重复挂载，以及在 `.route(prefix, child)` 之后继续在父路由上注册的路由。
- 点击路由时精准跳转到对应路径字符串字面量，同时保留完整调用表达式以支持文档展示。

### Endpoints 工具窗口面板

- **HTTP 客户端**：使用 IDE 内置协议常量和大写 HTTP 方法生成可直接运行的请求（默认 `http://localhost:3000/...`），并为已注册的每个方法生成一条可编辑请求。
- **OpenAPI**：提取 JSDoc 中的 `@summary`、`@description` 与 `@tag` 元数据，并将 Hono 的 `:param` 和 `*` 路径段转换为 OpenAPI 路径参数。
- **文档（Documentation）**：复用 IDE 原生 JavaScript/TypeScript 快速文档面板，直接面向路由的 HTTP 方法引用（`.get`、`.post` 等）展示带语法高亮的重载签名、标准 JSDoc 和 PSI 链接跳转，无需解析处理函数、拼接自定义 HTML 或启动预热。
- **客户端示例（Client Examples）**：提供原生 URL 目标数据，支持内置的客户端代码示例面板（如 JavaScript Fetch、cURL）。

### 客户端代码跳转

- **Hono RPC 客户端**：支持在 `$get`–`$head`、`$path`、`$url`、限定路径段（如 `':id'`）、解构绑定以及类型索引访问（`InferRequestType`、`InferResponseType`、`AppClient['users']['$post']`）上执行**转到声明**，直接跳转到对应的路由路径字面量，同时不会在客户端代码添加装订线图标或多余的 Endpoints 条目。
- **客户端来源与编译声明回溯**：支持在词法作用域内解析 `hc`、`testClient`、`Client`、`ReturnType<typeof hc<AppType>>` 以及带类型的 `Proxy`/`AppClient` 包装器；通过 Source Map v3（`.d.ts.map`）以及 `package.json` / `tsconfig` 解析（含 `exports` 通配符模式、条件导出、`null` 排除、`extends` 与 `${configDir}`）将工作区内的 `.d.ts` 声明映射回后端源码，并在无源码映射时支持基于编译 `.d.ts` Schema 的回退。
- **URL 字面量与 `app.request()`**：为 HTTP URL 字面量（如 `fetch`）以及直接调用的 `app.request()` 提供**转到声明**与 URL 候选项——按接收路由器自身的实时路由表匹配、将 `HEAD` 请求映射到对应的 `GET` 处理函数、遵循最后一个 `method` 属性及后续对象展开（spread），并在末尾模板表达式场景优先匹配相同深度的路由。

### 编辑器装订线操作与查找用法

- 在 Hono 构造函数、`.route()` 挂载、`.basePath()` 前缀及 HTTP 路由方法左侧的编辑器装订线显示地球图标。
- **查找用法**：支持从编辑器装订线与 Endpoints 工具窗口按 HTTP 方法范围将具体请求路径匹配到静态路径、参数化路径（`:id`、正则约束、可选参数）以及通配符路径（`*`），覆盖 HTTP 客户端文件、`fetch` URL 字面量、`app.request()` 调用以及已索引的 Hono RPC 客户端引用（包含测试文件）。
- **在 HTTP 客户端中生成请求**：为当前所选路径与挂载下精确注册的 HTTP 方法生成请求（例如在 `.route('/mirror', inventory)` 旁点击地球图标会生成 `POST /mirror` 和 `OPTIONS /mirror`）。
- **复制路径**：将当前节点解析出的完整 URL 复制到剪贴板。
- **显示所有端点**：打开 **Endpoints** 工具窗口并自动筛选到当前模块与 Hono 框架。
- **转到父上下文**：跳转到包裹当前路由的上级 `.basePath()` 或 `.route()` 声明位置。

### Code Vision 父路径提示与本地化

- 在链式调用的静态 Hono 路由器与路由路径上方显示解析后的完整 URL（根路由器显示 `/`）。
- 同一子路由被挂载到多个路径时，会合并显示简短标签（例如 `/.../items/:id`）并以 `▾` 标记；点击可打开**选择导航上下文**弹窗，展示每条完整 URL、文件名与行号，逐级跳回外层 `.basePath()`、`.route()` 直至根声明。
- 可在 **设置 → 编辑器 → 内嵌提示 → 代码视觉（Code Vision）** 中开关 **Hono 父上下文** 提示。
- 导航菜单、Code Vision 设置项与诊断提示均提供 **English** 与 **简体中文** 双语支持。

### 性能与索引范围

- 使用持久化的 `FileBasedIndex`（`HonoRouteIndex` 与 `HonoClientIndex`，后者同时索引测试文件以供查找用法）在索引期增量提取单文件 Hono 路由候选与 RPC 终端成员候选，扫描时仅读取命中的文件。
- Endpoints、装订线、客户端跳转与 Code Vision 共享同一份项目级路由与挂载图缓存，仅在 JavaScript/TypeScript PSI、JS/TS 或模块解析配置（`tsconfig*.json`、`jsconfig*.json`、`package.json`）的 VFS 内容、项目根目录、VFS 文件结构或索引状态变化时失效，并在索引阶段自动延后分析；独立的 `HonoDeclarationCacheTracker` 负责追踪清单文件、`tsconfig`/`jsconfig`、`.map` 源码映射以及 `node_modules` 中的声明原地更新，不会导致 `routeGraph` 失效。
- 仅扫描项目内容目录，排除 `node_modules`、纯依赖目录、显式排除目录及测试文件（IDE 标记的测试源码根目录、`*.test.*`、`*.spec.*`、`__tests__/` 以及顶层 `test/` 与 `tests/` 目录），但不会误排同时被标记为 TypeScript 库根的项目源码文件。

## 支持语法示例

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

同样支持 CommonJS 解构导入：

```js
const { Hono: App } = require('hono')

const legacy = new App()
legacy.get('/health', checkHealth)
```

## 当前限制与语义说明

- **静态路由图**：插件基于静态分析构建路由图，而不是在运行时执行代码。`.route(prefix, child)` 仅复制调用时子路由已经注册的端点，且不会将该前缀应用到之后在父路由注册的端点；`.basePath()` 返回共享同一路由表的前缀视图，因此只有后续在该视图上注册的路由才会带上前缀。
- **未支持的语法**：动态前缀、无法解析的路由引用、外部 `mount()`、`all()` / `on()` 展开、常量路径表达式求值以及校验器/Schema 元数据（如 `zValidator`）尚未实现，遇到时会保持未解析而不会盲目猜测。
- **文档面板机制**：Endpoints 文档目标通过 IntelliJ Platform 公开文档 API、PSI 智能指针和可取消读操作，携带各自调用点上下文解析路由的 HTTP 方法引用；挂起请求会随代码编辑更新并在删除后失效，编辑器内的常规悬停文档仍由 IDE 原生处理。
- **路由图组装粒度**：单文件候选提取已通过 `FileBasedIndex` 持久化并按文件增量更新，跨文件路由图组装仍在 JavaScript/TypeScript PSI 或 VFS 变更时按项目粒度重建缓存。仅在编辑器中修改且尚未保存的 `tsconfig*.json`、`jsconfig*.json` 或 `package.json` 改动不会主动清空已缓存的路由图，保存（或磁盘更新）或触发 JS/TS 文件、项目根目录、VFS 结构或索引状态变更后才会失效。

## 排查缺失路由

如果预期中的路由文件未出现在 **Endpoints** 工具窗口中，请打开该文件并执行 **查找操作（Find Action）→ 复制 Hono 文件诊断信息**（英文界面为 **Copy Hono File Diagnostics**）。

该操作在后台以只读方式运行，并将诊断报告复制到剪贴板，内容包括文件索引标记、单文件分析路由数、项目模型路由数、构造函数 PSI 类型、解析结果类型、导入来源、本地绑定类型及导航目标偏移量。报告**不包含**源代码、处理函数体或路由路径字符串（分享前请检查其中包含的文件路径）。

| 诊断结果 | 可能原因 |
| --- | --- |
| `File analysis routes > 0`，但 `Project model routes in file = 0` | 文件发现范围、项目内容根目录、排除目录配置或缓存问题 |
| 两项路由数均为 `0` | 构造函数/导入解析失败，或使用了尚未支持的路由写法 |
| 两项路由数均大于 `0`，但工具窗口为空 | Endpoints 工具窗口的当前筛选条件或框架选择问题 |

## 项目架构

插件将 Hono 静态分析逻辑与 JetBrains Endpoints 及编辑器适配层清晰解耦：

```text
JavaScript / TypeScript PSI
          ↓
    HonoProjectScanner
          ↓
    路由与挂载数据模型
          ↓
     HonoProjectModel
       ↙          ↘
Endpoints 工具窗口  编辑器装订线与 Code Vision
```

源码位于 `src/main/kotlin/io/github/darleywey/honoendpoints/`：

- `framework/` — Hono 符号定义、路径工具与轻量级框架探测
- `analysis/` — PSI 构造函数/路由器解析、Hono RPC 客户端与 `AppType` 解析、编译声明与 Source Map 回溯、路由图构建及索引/扫描
- `model/` — 独立于 Endpoints API 的端点、路由图与挂载索引数据模型
- `project/` — 项目级缓存与变更跟踪器失效管理
- `endpoints/` — JetBrains Endpoints 提供程序、HTTP 客户端 URL 目标、URL 解析器、`app.request()` 引用、RPC 转到声明、OpenAPI 元数据及公开原生文档适配器
- `gutter/` — 编辑器装订线图标、快捷导航操作、Code Vision 父上下文提示及查找用法搜索器
- `diagnostics/` — 只读文件索引与 PSI 诊断操作

未来接入 `zValidator`、OpenAPI 或 Schema 扩展时，应在路由模型上补充元数据，而不是取代静态 PSI 路由发现作为唯一事实来源。

## 兼容性与安装

- **IDE 要求**：WebStorm `2026.2+`（以及其他启用了 JavaScript 与 Endpoints 插件的 JetBrains IDE，如 IntelliJ IDEA Ultimate）
- **插件 ID**：`io.github.darleywey.hono-endpoints`

直接从 [JetBrains Marketplace](https://plugins.jetbrains.com/plugin/34189-hono-endpoints) 安装：

1. 在 IDE 中打开 **设置（Settings）→ 插件（Plugins）→ Marketplace**。
2. 搜索 **Hono Endpoints** 并点击安装。

也可以从 [GitHub Releases](https://github.com/Darley-Wey/hono-endpoints/releases) 下载通过校验的插件 ZIP 包，通过 **设置 → 插件 → ⚙️ → 从磁盘安装插件...** 手动安装，或在本地运行 `./gradlew buildPlugin` 构建。

## 本地开发

### 环境要求

- **JDK 25**
- **Gradle 9.7+**（仓库已自带 Wrapper：`./gradlew`）
- **Node.js 22+**（用于运行 Hono 冒烟示例的运行时测试）

项目面向 WebStorm `2026.2.0.1`，使用 IntelliJ Platform Gradle Plugin `2.18.1` 与 Gradle Changelog Plugin `2.5.0`，以 Kotlin `2.4.0` 编译至 JVM 25，并复用 IDE 内置的 Kotlin 标准库。

### 常用命令

```bash
# 运行 Kotlin 单元测试及 WebStorm PSI/集成测试
./gradlew test

# 使用本地已安装的 IDE 运行测试（避免下载默认 SDK）
./gradlew test -PlocalIdePath=/path/to/WebStorm.app

# 启动带插件的沙盒 WebStorm 实例
./gradlew runIde

# 构建可安装的插件 ZIP（输出至 build/distributions/）
./gradlew buildPlugin

# 检查 IDE 兼容性与 Gradle 插件配置
./gradlew verifyPlugin verifyPluginProjectConfiguration
```

### 冒烟示例与集成测试

WebStorm 集成测试套件与 Node.js Hono 运行时测试套件共享 [`examples/smoke/`](examples/smoke/README.md) 示例（包含可运行的 `fetch`、`hc`、带类型 `AppClient` Proxy 与 `testClient`/`app.request()` 客户端示例）及其路由预期清单（`examples/smoke/expected-routes.json`）：

```bash
# 运行 WebStorm 冒烟集成测试
./gradlew test --tests '*SmokeExampleIntegrationTest'

# 直接在 Node.js 中运行 Hono 路由验证
cd examples/smoke
npm ci --ignore-scripts
npm test
```

## 自动发布流程

推送稳定的版本标签（如 `v1.1.0`）会触发 CI 自动运行测试、构建插件 ZIP，并针对 WebStorm `2026.2.2` 执行兼容性校验。标签必须与 `gradle.properties` 中的 `pluginVersion` 一致，且 [CHANGELOG.md](CHANGELOG.md) 中必须包含对应的 `## [<version>]` 版本节（构建时会自动将其渲染为 HTML 注入 `plugin.xml` 的 `<change-notes>`）。

校验全部通过后，会并行执行两个独立的发布任务：

- **GitHub Release**：使用工作流内置的 `GITHUB_TOKEN` 创建发行版、生成发布说明并上传校验通过的 ZIP。
- **JetBrains Marketplace**：使用仓库密钥 `PUBLISH_TOKEN`（在 GitHub **Settings → Secrets and variables → Actions** 中配置）将同一份已校验 ZIP 发布至默认渠道。

```bash
git tag v1.1.0
git push origin v1.1.0
```

可在 **Actions → CI** 中查看进度，测试报告与 Plugin Verifier 报告均会作为构建产物保留。若仅单个发布任务失败，修复后仅需重跑失败任务，切勿对同一版本重复执行已成功的 Marketplace 上传。

完整版本变更记录见 [CHANGELOG.md](CHANGELOG.md)。

## 后续规划

- 支持常量路径表达式求值
- 支持 `all()` 与 `on()` 路由展开
- 支持文件级缓存与增量路由图更新
- 为 `zValidator` 和 Standard Schema 校验器提供请求元数据扩展

## 开源协议

[Apache-2.0](LICENSE)
