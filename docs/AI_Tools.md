# KBrowser AI Tools — Agent 工具层参考

> KBrowser 内置一个传输无关的 AI 工具层（`xyz.kbrowser.toolcall`），把浏览器自动化能力收敛为
> 8 个面向 LLM agent 的工具。宿主（如 AI 驱动的桌面应用）把它注册进自己的 tool registry 即可。
> demo 里另带一个 MCP stdio transport——**仅用于开发调试**（让外部 AI 助手连上真实浏览器
> 跑 agent 循环来调试 KBrowser），不是库功能，见文末说明。

## 架构

```
shared/src/jvmMain/xyz/kbrowser/toolcall/          ← KBrowser 库（传输无关）
  BrowserTools         8 个工具：ToolSpec（名称+描述+JSON Schema）+ call() 分发
  BrowserToolSession   宿主注入接口：tab 解析/创建/关闭/列举策略
  ToolResult/ToolContent/ToolSpec/ToolTabInfo  数据模型

desktopApp/.../mcp/McpMain.kt                      ← Demo（纯传输）
  McpTransport         stdio JSON-RPC 2.0（MCP 协议 2025-06-18）
  DemoTabSession       演示性 session：新窗口自动接管、LRU 活跃 tab、last-tab 保护
```

宿主内嵌用法：

```kotlin
val tools = BrowserTools(mySessionImpl)        // mySessionImpl: BrowserToolSession
registry.register(tools.listSpecs())           // schema 注册进宿主 tool registry
val result: ToolResult = tools.call("browser_act", argsJson)
```

### Demo 自带的 MCP transport（调试工具，不是库功能）

> **这东西的定位是"开发调试后门"，不是 KBrowser 的功能。**
>
> 用途只有一个：把 demo 进程挂到你的 AI 编码助手（opencode / Claude）上，让 AI 真实
> 驱动一个浏览器跑 agent 循环，来调试 KBrowser 本身或验证 agent 工具设计。
> 实际价值已被验证：Enter 键提交失效、AX 树渲染竞态、stale refid 报错不友好——这些
> 问题全是"AI 连上 MCP 自己跑出来的"，靠写单元测试发现不了。
>
> 给宿主应用接入 AI 工具，**直接内嵌 `BrowserTools`（见上节），不要走 MCP**——内嵌
> 是进程内函数调用，没有协议开销，还能共享宿主上下文（凭据、workspace、业务逻辑）。
> MCP 只在"宿主进程外部的 AI"需要操作浏览器时才有意义。

demo 进程可以把同一套工具以 MCP stdio server 的形式暴露给外部 AI 客户端——仅是
`BrowserTools` 的一个 transport 适配器，库本身不依赖 MCP：

```bash
./gradlew :desktopApp:runMcpServer            # 或 exportMcpLaunch 生成免 Gradle 启动脚本
```

opencode 配置示例（`~/.config/opencode/opencode.json`）：

```json
{
  "mcp": {
    "kbrowser": {
      "type": "local",
      "command": ["/绝对路径/KBrowser/desktopApp/build/mcp/run-mcp-server.sh"],
      "enabled": true
    }
  }
}
```

Claude Code: `claude mcp add kbrowser -- /绝对路径/run-mcp-server.sh`。
启动后可用 8 个 SDK 工具和 Demo 专用的 `browser_eval` 测试工具。

## Agent 循环

```
browser_navigate(url)                → pageId + snapshot（refid 句柄）
browser_act(click, refid)            → 点击前核对当前目标和遮挡
browser_observe(kind=delta)          → 刚才发生了什么（导航/弹窗/报错/请求）
browser_act(wait_for, text=...)      → 时序控制
browser_act(scroll_to, refid)        → 视口外元素滚入
browser_tabs(close_others)           → 收尾清理
```

操作和读取使用快照中的 ref。鼠标按下前会复查目标和遮挡。省略 `pageId` 时使用当前活跃页。

---

## 工具参考

### browser_navigate

加载 URL 并等待完成，自动返回 `pageId` 头部 + 页面 snapshot（含渲染竞态防护：AX 树为空时重试）。

| 参数 | 类型 | 说明 |
|---|---|---|
| `url` | string, **required** | 绝对 URL（支持 `data:` 页面） |
| `newTab` | boolean | true 时在新的受管 tab 打开（返回新 pageId） |
| `pageId` | string | 目标 tab；缺省 = 活跃 tab |

### browser_navigate_back

历史回退，返回回退后页面的 snapshot + pageId。无可回退历史时报错。

| 参数 | 类型 | 说明 |
|---|---|---|
| `pageId` | string | 目标 tab；缺省 = 活跃 tab |

### browser_snapshot

返回每个节点占一行的语义快照。把 `[ref=...]` 中的值作为 `refid` 传给 `browser_act` 或 `browser_get`。导航到新文档后重新获取 refid。

| 参数 | 类型 | 说明 |
|---|---|---|
| `mode` | string | `viewport`（默认，视口内元素，token 最省）/ `clean`（全页面，用于找视口外元素） |
| `compact` | boolean | 删除空分支，默认开启 |
| `interactive` | boolean | 仅保留有 ref 的控件和语义节点，默认关闭 |
| `depth` | integer | 最大输出深度，根节点深度为 0 |
| `selector` | string | 只输出匹配第一个 CSS 元素的子树（JVM CDP） |
| `urls` | boolean | 包含链接的 href，默认关闭 |
| `pageId` | string | 目标 tab |

下面是工具的快照示例。SDK 的 `SnapshotResult.text` 省略工具层的 `pageId`。

```text
pageId: "8721"
url: "https://shop.example/cart"
innerWidth: 1280
innerHeight: 720
scrollX: 0
scrollY: 0
nodes:
- region "结果列表" [ref=r10] [scrollable=true]
  - button "提交" [ref=r23] [occludedBy=backend:314]
```

`occludedBy` 是取样时的中心点遮挡线索，值可以是 ref 或 `backend:<id>`。使用本次快照实际输出的 ref。滚动容器通过 `[scrollable=true]` 标记，复选框状态例如 `[checked=true]`。

### browser_read

读取当前标签页已经渲染的正文，用于总结和抽取资料。默认返回 Markdown，也可以直接读纯文本。工具优先读主区域或文章，输出包含页面标题和 URL。

| 参数 | 类型 | 说明 |
|---|---|---|
| `format` | string | `markdown`（默认）或 `text` |
| `selector` | string | 可选。只读首个匹配的 CSS 子树 |
| `pageId` | string | 目标 tab，省略时使用活动 tab |

要根据节点执行点击或输入时，使用 `browser_snapshot` 的 ref。

### browser_act

交互工具。普通 JVM 点击在派发 CDP 鼠标事件前解析当前节点并检查遮挡。提交、导航等结果可用 `browser_get` 或 `browser_observe` 读取。

| `action` | 必需参数 | 说明 |
|---|---|---|
| `click` | `refid` | 实时定位与遮挡预检，通过后派发 CDP 鼠标事件 |
| `type` | `refid`, `text` | 直接聚焦目标，再插入文本。可选 `delayMs` 控制逐字间隔 |
| `fill` | `refid`, `text` | JS 设值 + 回读验证（长文本用它，不用 `type`） |
| `select` | `refid`, `text` | `<select>` 选中匹配 option |
| `press` | `key`, 可选 `refid` | 有 refid 先聚焦；支持组合键 `"Control+a"` |
| `hover` | `refid` | 物理悬停 |
| `scroll` | 可选 `refid`、`dx`、`dy` | 有 `refid` 时滚动该元素。无 `refid` 时滚动整页。返回实际滚动量 |
| `wheel` | 文档坐标 `x,y`，`dx,dy` | 在坐标处发送滚轮输入，允许浏览器按默认规则传播 |
| `scroll_to` | `refid` | 元素滚入视口中心；返回实际 rect 验证可见性 |
| `drag` | `startRefid`, `endRefid` | 物理拖拽 |
| `upload` | `refid`, `paths` | CDP `DOM.setFileInputFiles`，无需文件对话框（仅 JVM） |
| `dialog` | 可选 `accept`（默认 true）、`promptText` | 处理 `browser_observe(kind="delta")` 报告的 JS alert/confirm/prompt |
| `wait_for` | `text` / `textGone` / `urlPattern` / `selector`（至少一个） | 也可用 `selector` 等待 `visible`、`hidden`、`attached` 或 `detached`。条件取 AND，默认超时 10s，最大 60s |
| `reload` | — | 重新加载当前页（之后需重新 snapshot） |
| `wait` | `ms` | 纯等待（≤10s），能用 `wait_for` 时优先 `wait_for` |

桌面宿主在任务开始时调用 `page.setInteractionLocked(true)`，结束时解锁。自动化期间，网页的原生 `alert()` 会被抑制，脚本继续执行。其他原生 JavaScript 对话框通过 `browser_observe` 暴露给 agent，可用 `browser_act` 的 `dialog` 动作应答。

### browser_get

通过快照的 `refid` 读取当前 DOM 元素，返回文本、值、勾选和禁用状态、视口坐标，以及可选的指定 DOM 属性。

| 参数 | 类型 | 说明 |
|---|---|---|
| `refid` | string | 快照中的目标元素引用 |
| `attribute` | string | 可选属性名，例如 `href` 或 `aria-expanded` |
| `pageId` | string | 目标 tab，缺省为活跃 tab |

工具返回一个包含 JSON 的文本项。下面是勾选框的返回示例。没有值、勾选状态或指定属性时，对应字段为 `null`。`rect` 使用 CSS 视口像素。

```json
{
  "tag": "input",
  "text": "",
  "value": "on",
  "checked": true,
  "disabled": false,
  "attribute": "gift-wrap",
  "rect": {"x": 20, "y": 630, "width": 16, "height": 16}
}
```

### browser_observe

不取 snapshot 查询页面状态。

| `kind` | 参数 | 返回 |
|---|---|---|
| `delta`（默认） | — | 自上次查询以来的增量：URL 变化、`navigated`、活动弹窗、console/JS/网络错误、XHR/Fetch 请求列表（含 `requestId`） |
| `body` | `requestId` | 该请求的响应体（CDP 缓存有淘汰，尽早取） |
| `health` | — | 堆内存、DOM 节点数、错误计数、崩溃状态 |
| `screenshot` | `quality`(1-99 可选) | 页面截图；带 `quality` 返回 JPEG（省 token），否则 PNG。像素与 CSS 坐标 1:1 |
| `tabs` | — | 打开的 tab 列表（同 `browser_tabs action=list`） |

### browser_tabs

多 tab 管理。新窗口请求（target=_blank 等）自动变成受管 tab。

| `action` | 参数 | 说明 |
|---|---|---|
| `list`（默认） | — | 列出所有 tab：pageId、url、title、是否活跃、idle 秒数 |
| `close` | `pageId` | 关闭指定 tab（拒绝关闭最后一个） |
| `close_others` | — | 关闭除活跃 tab 外的所有 tab（多 tab 任务收尾） |

### Demo 测试工具 browser_eval

Demo transport 提供 `browser_eval` 给回归脚本读取测试页面状态。宿主注册的 `BrowserTools` 提供基于 ref 的 `browser_get` 和 `browser_act`。

| 参数 | 类型 | 说明 |
|---|---|---|
| `expression` | string, **required** | 应返回 string/number/可 JSON 序列化值 |
| `pageId` | string | 目标 tab |

---

## 返回格式与错误约定

| 工具 | 载荷 |
|---|---|
| `browser_navigate`、`browser_navigate_back`、`browser_snapshot` | 一个文本项，包含 `pageId` 和紧凑快照文本。接近工具预算时标记 `truncated: true` |
| `browser_act` | 一个动作结果文本项，例如 `ok (scrolled dx=0.0 dy=160.0)`、`ok (unchanged dx=0.0 dy=0.0)`、`sent (no verification available)` 或 `FAILED: click intercepted by div#overlay` |
| `browser_read` | 一个文本项，包含 `pageId`、URL、标题、正文和可选的 `truncated: true` |
| `browser_get`、`browser_tabs(action=list)` | 一个包含 JSON 的文本项 |
| `browser_observe(kind=delta)` | JSON 文本，包含 `url`、`navigated`、`activeDialog`（字符串或 null）、`errors` 和 `requests` |
| `browser_observe(kind=screenshot)` | 图像项。在 MCP 里含 Base64 `data` 和 `mimeType` |
| `browser_eval` | 结果文本，结构值可在调用方解析 |

工具异常和失效 ref 返回 `isError: true`，文本以 `ERROR:` 开头。预检拦截等动作结果会返回 `FAILED: ...`，此时 `isError` 仍为 `false`。两种情况都需要调用方处理。遇到 `STALE_REFID` 时重新获取快照。显示 `sent, unverified (JavaScript dialog opened; …)` 时先调用 `browser_observe` 获取弹窗信息，然后通过 `browser_act` 的 `dialog` 动作应答。

## 桌面 SDK 验收

使用带 JCEF 的 JetBrains Runtime，从仓库根目录执行。两项任务分别运行离屏 OSR 和挂载窗口的非 OSR，断言实际的 `page.isOSR` (KBrowser 0.2.3+)，再直接调用 `KBrowser.newPage()` 和 `KBPage` 验证整页、浮窗、加载更多列表的独立滚动，以及实时读取、遮挡、原生确认框应答和 PNG 截图。

```bash
./gradlew :desktopApp:verifyDesktopSdk :desktopApp:verifyDesktopSdkWindowed
```

Demo 自带的 MCP server 只用于让 AI 驱动 Demo。需要调试这个测试入口时可运行 `./gradlew :desktopApp:exportMcpLaunch` 和 `python3 desktopApp/scripts/test_nested_scroll.py`。SDK 调用和验收均不需要它。移动端使用通用 `KBWebView`。

## 刻意不暴露的能力

- **selector 定位器全家**（getByRole/getByText/...）：工具使用快照中的 refid
- **手动 js 系列**（jsClick/jsFill/...）：给宿主代码显式使用
- **坐标点击**（clickByCoordinates）：给宿主使用；工具层的坐标输入只用于显式 `wheel`
- **执行任意 CDP 命令**：仅供 SDK 内部使用
