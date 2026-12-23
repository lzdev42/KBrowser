# KBrowser API 参考文档

> [← 返回自述文件](../README_zh.md)

[English](KBrowser_API_Reference.md) | 简体中文

> **坐标系统**：全文所有坐标均为 **CSS 文档像素**，截图与交互坐标完全一致。

---

## 1. 快速开始

> 依赖配置、JBR 设置（JVM 参数 + Gradle daemon JVM）详见 [README 快速集成](../README_zh.md#快速集成)。

> 显示网页用 `KBWebView`（[§ 2](#2-kbwebview--ui-组件层)）；自动化操作用 `KBPage`（[§ 3](#3-kbpage--自动化控制层)）。同一视图既要显示又要自动化时，把 `page.webView` 挂载到 `KBWebView` Composable。

JVM 平台必须在 `application {}` 之前完成初始化：

```kotlin
import xyz.kbrowser.webview.KBrowser
import xyz.kbrowser.webview.initializeKBrowser
import androidx.compose.ui.window.application

fun main() {
    // 1. 配置存储路径与渲染模式
    KBrowser.initializeConfig(
        storageDir = "/path/to/cache",
        useOsr = true   // 默认
    )

    // 2. 初始化 JCEF 引擎（必须在任何 UI 初始化之前调用）
    kotlinx.coroutines.runBlocking {
        initializeKBrowser()
    }

    // 3. 启动 Compose 应用
    application {
        Window(onCloseRequest = ::exitApplication) {
            App()
        }
    }
}
```

### KBrowser 对象

| 方法 / 属性 | 说明 |
|------------|------|
| `KBrowser.initializeConfig(storageDir: String?, useOsr: Boolean = true)` | 配置存储目录与渲染模式。必须在 `initializeKBrowser()` 和 `newPage()` 之前调用。`useOsr` 决定渲染模式（见 README 渲染模式章节），初始化后不可更改。 |
| `KBrowser.newPage(profile: KBProfile? = null, viewportWidth: Int? = null, viewportHeight: Int? = null): KBPage` | 创建 Page。不传 viewport：供挂载到 `KBWebView` Composable 显示，渲染尺寸由 Compose 的 `modifier` 决定。传 viewport（如 1280×720）：page 不挂任何 UI，以固定尺寸离屏渲染，用于后台自动化（截图、CDP、AX Tree）。导航用 `page.loadUrl(url)`（suspend，返回时加载完成）。 |
| `KBrowser.pages: StateFlow<List<KBPage>>` | 当前所有打开页面的响应式流 |
| `KBrowser.getPages(): List<KBPage>` | 同步获取当前所有打开页面的快照 |
| `KBrowser.shutdown()` | 关闭所有页面并执行全局资源清理 |

---

## 2. KBWebView — UI 组件层

`KBWebView` 是平台无关的纯净 WebView 接口。通过 `rememberKBWebView(initialUrl, profile?)` 创建，通过 `@Composable KBWebView` 挂载。`profile` 参数可选，传入 `KBProfile` 可为该实例隔离 Cookie/缓存。

### 状态流

| 属性 | 类型 | 说明 |
|------|------|------|
| `currentUrl` | `StateFlow<String?>` | 当前页面 URL |
| `currentTitle` | `StateFlow<String?>` | 当前页面标题 |
| `loadingState` | `StateFlow<LoadingState>` | 加载状态：`Initializing` / `Loading` / `Finished` / `Error(errorCode, description, failingUrl)` |
| `progress` | `StateFlow<Float>` | 加载进度 0.0f ~ 1.0f |
| `canGoBack` | `StateFlow<Boolean>` | 是否可后退 |
| `canGoForward` | `StateFlow<Boolean>` | 是否可前进 |

### 导航方法

| 方法 | 说明 |
|------|------|
| `loadUrl(url: String)` | 加载 URL |
| `loadHtml(html: String)` | 加载 HTML 字符串 |
| `reload()` | 刷新 |
| `stopLoading()` | 停止加载 |
| `goBack()` | 后退 |
| `goForward()` | 前进 |

### JS 交互（Native <-> Web）

| 方法 | 说明 |
|------|------|
| `evaluateJavascript(script, callback?)` | 从 Kotlin 执行 JS，结果可选通过 callback 返回 |
| `registerJsCallback(name, callback)` | **单向通知**：注册后 JS 通过 `window.<name>(data)` 调用，无返回值 |
| `unregisterJsCallback(name)` | 注销 JS 单向回调 |
| `registerJsHandler(name, handler)` | **双向请求**：注册有返回值的 Handler。JS 可 `await window.<name>(data)` 获取结果 |
| `unregisterJsHandler(name)` | 注销 JS 双向请求 Handler |

> **注意**：Handler 在后台线程执行，不要在其中直接操作 UI。

### 生命周期与其他

| 方法 | 说明 |
|------|------|
| `clearCacheAndCookies()` | 清除当前 Profile 的缓存与 Cookie |
| `destroy()` | 销毁 WebView，释放资源 |
| `setWebViewClient(client?)` | 设置页面加载回调 |
| `setWebChromeClient(client?)` | 设置 JS 对话框 / 权限回调 |
| `suspend takeScreenshot(): KBScreenshot?` | CDP 截图，返回 [KBScreenshot](#6-数据结构)（CSS 像素尺寸，已按 DPR 缩放） |
| `var backgroundColor: Color` | 网页背景色，默认黑色。JVM 上同时设置外层 Swing 容器与 CEF 渲染层底色；Android/iOS 空实现 |
| `val debug: KBDebug` | CDP 调试 API（见 [调试 API](#9-调试-apikbdebug)） |
| `var onNewWindowRequest: ((url: String) -> Unit)?` | 新标签页/新窗口请求回调；不设置时静默丢弃 |
| `setInteractionLocked(locked: Boolean)` | 桌面 OSR 自动化覆盖层。锁定时显示动态边光及「停止任务」「接管控制」，拦截网页上的用户输入，CDP 继续执行。 |
| `updateMouseTrail(viewportX: Int, viewportY: Int)` | 给锁定层补发指针位置，坐标以浏览器视口 CSS 像素为单位。ref 和坐标指针操作会自动反馈。 |
| `var onFileDialogRequest: ((request: KBFileDialogRequest, callback: KBFileDialogCallback) -> Unit)?` | 文件对话框回调。设置后由调用方处理文件选择；不设置时静默取消。 |

桌面 OSR 中，导入 `xyz.kbrowser.webview.setInteractionLocked` 后可调用 `page.setInteractionLocked(true, onStop = { … }, onTakeover = { … })`。「停止任务」只触发 `onStop`，「接管控制」只触发 `onTakeover`。回调可挂起，成功返回后解锁，失败则保持锁定并可重试。未提供停止回调时，「停止任务」禁用。非 OSR 和移动端没有这个覆盖层。 传入 `text = AutomationOverlayText(...)` 可以自定义状态、按钮、处理中、失败和禁用提示文案。调用方提供翻译，可直接传入自己的资源字符串。

桌面端通过 `page.isAutomationActive` 读取自动化状态。锁定期间抑制原生 JavaScript `alert()`，后台 OSR 和非 OSR 页面也适用。

### Composable 用法示例

```kotlin
@Composable
fun BrowserScreen() {
    val webView = rememberKBWebView(initialUrl = "https://example.com")

    LaunchedEffect(webView) {
        webView.setWebViewClient(object : KBWebViewClient {
            override fun onPageStarted(url: String) {}
            override fun onPageFinished(url: String) {}
            override fun onReceivedError(error: Diagnostics) {}
        })
        webView.onNewWindowRequest = { url -> webView.loadUrl(url) }
    }

    Column(Modifier.fillMaxSize()) {
        KBWebView(webView = webView, modifier = Modifier.weight(1f))
        Row {
            Button(onClick = { webView.goBack() }) { Text("←") }
            Button(onClick = { webView.goForward() }) { Text("→") }
            Button(onClick = { webView.reload() }) { Text("↺") }
        }
    }
}
```

---

## 3. KBPage — 自动化控制层

**启用遥控或桌面自动化**：先给应用 JVM 配置带 JCEF 的 JBR 和 [JVM 参数](Desktop_Automation.md#configure-the-application-jvm)，再初始化引擎并创建 `KBPage`。普通操作直接用 `KBPage`。需要诊断或原生对话框时先调用 `page.debug.enable()`。OSR 默认使用 Remote CEF，可用 `-Dkbrowser.jcef.remote=false` 切换为本地 OSR。带「停止任务」和「接管控制」的界面通过挂载的 OSR 页面和 `setInteractionLocked` 启用。

### 桌面 Markdown 和 PDF 导出

```kotlin
import java.nio.file.Files
import java.nio.file.Path
import xyz.kbrowser.webview.KBMarkdown
import xyz.kbrowser.webview.KBPdf

val html = KBMarkdown.toHtml(markdown)
Files.write(Path.of("report.pdf"), KBPdf.fromHtml(html))

val fonts = mapOf("Report Mongolian" to Files.readAllBytes(Path.of("Mongolian.ttf")))
val pdfFromCustomHtml = KBPdf.fromHtml(customHtml, fonts = fonts)
```

`KBMarkdown.toHtml(markdown, css)` 返回完整的 HTML 字符串，无需初始化浏览器。它支持 CommonMark 和 GitHub 风格表格，会转义 Markdown 内嵌的 HTML。可选的 `css` 会追加到默认样式表。

`KBPdf.fromHtml(html, fonts)` 是挂起函数，接收可信的 HTML 文档或片段，返回 PDF 字节。HTML 可以来自 `KBMarkdown.toHtml`，也可以由调用方自己的渲染器生成。打印排版由 HTML 的 CSS 决定，可用 `@page` 指定纸张大小和页边距。PDF 导出需要先初始化 KBrowser 并启用 OSR。

PDF 导出会等待页面加载、字体、图片以及标准 `.mermaid` 容器中的 SVG。由应用异步挂载的内容可传入渲染完成后才出现的 CSS 选择器，例如 `KBPdf.fromHtml(html, waitForSelector = "[data-pdf-ready]")`。传入后以该选择器作为渲染完成信号。页面加载后 30 秒内未就绪会报超时。

`fonts` 可省略。键是 CSS 中使用的字体族名，值是 TTF、OTF 或 WOFF2 等字体文件的字节。上例中的自定义 HTML 在 CSS 里使用 `'Report Mongolian'`。KBrowser 会在打印前加载传入的字体。系统已安装的字体可直接在 CSS 中指定。

`KBPage` 是通过 `KBrowser.newPage()` 创建的桌面 JVM 自动化入口。移动端使用 [KBWebView](#2-kbwebview--ui-组件层) 显示和承载网页。

使用带 JCEF 的 JBR 运行 `./gradlew :desktopApp:verifyDesktopSdk :desktopApp:verifyDesktopSdkWindowed` 可分别验收 OSR 和非 OSR。非 OSR 测试需要可用的桌面并会打开一个测试窗口。JVM 上的只读属性 `page.isOSR` (KBrowser 0.2.3+) 返回浏览器实际是否离屏，包含启动时回退后的结果。远程 JCEF 是进程模式开关，当前仅在 OSR 配置中可启用。Demo 的 MCP server 仅用于 AI 测试 Demo。

### 属性

| 属性 | 类型 | 说明 |
|------|------|------|
| `uuid` | `String` | 创建时自动生成的唯一 ID |
| `webView` | `KBWebView` | 底层 WebView 实例 |
| `backgroundColor` | `Color` | 页面背景色，可读写 |
| `debug` | `KBDebug` | CDP 调试 API，代理到底层 WebView（见 [调试 API](#9-调试-apikbdebug)） |

### 状态流

通过 `page.webView` 读取 `currentUrl`、`currentTitle`、`loadingState` 和 `progress`。

### 导航

| 方法 | 说明 |
|------|------|
| `suspend loadUrl(url: String)` | 加载 URL，挂起直到 `onPageFinished`；取消时自动 `stopLoading()` |
| `suspend reload()` | 重新加载并等待主文档完成。重新获取快照后再使用 ref |
| `suspend goBack(timeoutMs: Long = 15_000)` | 后退并等待页面完成, 超时或无历史记录时抛出异常 |
| `suspend waitFor(text, textGone, urlPattern, timeoutMs = 10_000, selector = null, state = "visible")` | 同时等待给定条件。CSS 元素状态可用 `visible`、`hidden`、`attached` 和 `detached`。至少提供一项条件, 超时抛出异常 |
| `suspend evaluateJavascript(script: String): String` | 执行 JS，返回结果字符串 |
| `suspend clearCacheAndCookies()` | 清除缓存与 Cookie |
| `suspend screenshot(): ByteArray?` | CDP 截图，返回 CSS 像素大小的 PNG 字节 |
| `close()` | 销毁底层 WebView |

### 交互锁定与视觉反馈

| 方法 | 说明 |
|------|------|
| `setInteractionLocked(locked: Boolean)` | 桌面 OSR 自动化覆盖层。锁定时显示动态边光及「停止任务」「接管控制」，拦截网页上的用户输入，CDP 继续执行。 |
| `updateMouseTrail(viewportX: Int, viewportY: Int)` | 给锁定层补发指针位置，坐标以浏览器视口 CSS 像素为单位。ref 和坐标指针操作会自动反馈。 |

### 快照与实时读取

| 方法 | 返回与用法 |
|---|---|
| `suspend snapshot(mode: SnapshotMode = SnapshotMode.VIEWPORT): SnapshotResult` | 返回 `text: String`、`yaml: String` 和 `rawTree: AxTreeData`，来自同一次采集 |
| `suspend snapshot(mode: SnapshotMode, options: SnapshotOptions): SnapshotResult` | 使用下列可组合选项生成纯文本和 YAML。原始树来自同一次采集 |
| `suspend readPage(format = PageReadFormat.MARKDOWN, selector = null, maxCharacters = 80_000): PageReadResult` | 供 AI agent 读取当前页面正文，支持 Markdown 和纯文本，返回 URL、标题、正文和截断标记 |
| `suspend readElement(refid: String, attribute: String? = null): JsonObject` | 从实时 DOM 读取已给出 ref 的节点。字段见下文 |
| `AxTreeData.getCleanedAxTree(): AxTreeData` | 为调试叠层过滤矩形与视口相交的可见节点，并重算计数 |
| `AxTreeData.toYamlSnapshot(mode, options)`、`AxTreeData.toTextSnapshot(mode, options)` | 在已有原始树上序列化。CSS 子树需要调用 `KBPage.snapshot` |

`VIEWPORT` 保留与视口相交的节点及语义上下文。`CLEAN` 允许视口外的节点。两个模式都执行语义整理，并只给可操作节点和部分语义节点输出 ref。

| `SnapshotOptions` 字段 | 默认值 | 作用 |
|---|---|---|
| `compact` | `true` | 省略空分支 |
| `interactive` | `false` | 保留带 ref 的节点，包括可滚动容器及部分标题和表格节点 |
| `depth` | `null` | 最大输出深度，根节点为 0 |
| `selector` | `null` | 在 JVM CDP 中解析首个 CSS 匹配并限制到该子树 |
| `urls` | `false` | 输出可用的 `href` |
| `maxCharacters` | `null` | 预算不足时省略完整节点，并加 `truncated: true` |

给 agent 使用 `result.text`，每个节点占一行，例如 `- button "提交" [ref=r23] [occludedBy=backend:314]`。人工检查可读 `result.yaml`，代码需要结构化节点时读 `result.rawTree`。

YAML 顶层包含 `url`、`innerWidth`、`innerHeight`、`scrollX`、`scrollY` 和 `nodes`。`CLEAN` 还包含文档宽高。节点可以包含 `role`、`refid`、`text`、AX 状态字段、`hint`、`occludedBy` 和 `children`。YAML 里的状态值以字符串输出，例如 `checked: "true"`。`occludedBy` 描述取样时中心点的遮挡，引用可能是未输出的 ref 或 `backend:<id>`。点击前会再次做实时命中检查。

`readPage()` 读取主文档当前 DOM，保留当前会话中的内容和客户端已渲染的更新。默认优先读取主区域或文章，也可传入 CSS 选择器读取首个匹配的子树。`PageReadFormat.MARKDOWN` 保留标题、列表、链接和代码块，`PageReadFormat.TEXT` 输出纯文本。读取范围取决于当前已经渲染到 DOM 的内容。

`readElement` 返回 `tag`、`text`、`value`、`checked`、`disabled`、`attribute` 和 `rect`。`value`、`checked` 和 `attribute` 可以为 `null`。`checked` 也可以是原生布尔值或 ARIA 状态字符串。`rect` 是 CSS 视口坐标的 `x`、`y`、`width` 和 `height`。

```kotlin
val result = page.snapshot(
    SnapshotMode.CLEAN,
    SnapshotOptions(interactive = true, selector = "#checkout")
)
println(result.text)
val ref = result.rawTree.nodes.single { !it.ignored && it.role == "button" && it.text == "结算" }.refid
println(page.readElement(ref))
val click = page.click(ref)
println(click)
```

### 基于 ref 的交互

先调用 `snapshot()`，再使用当前页面输出的 ref。新文档使用新 ref。失效且有歧义的 ref 会抛出 `ElementNotFoundException`。

| 方法 | 返回与用法 |
|---|---|
| `suspend click(refid: String): OperationResult` | JVM 在操作时解析当前节点，滚入后测量，遮挡检查通过再派发 CDP 输入。派发成功后可以读取页面状态确认业务结果 |
| `suspend hover(refid: String)` | 对实时位置悬停 |
| `suspend scroll(refid: String, deltaX: Int, deltaY: Int): OperationResult` | 直接滚指定元素，返回实际 `dx/dy`。到边界会返回成功并标记 `unchanged` |
| `suspend scrollPage(deltaX: Int, deltaY: Int): OperationResult` | 只滚整页，返回实际 `dx/dy` |
| `suspend scrollIntoView(refid: String): OperationResult` | 将元素滚入视口，成功时 `detail` 包含滚动后的矩形 JSON |
| `suspend drag(startRefid: String, endRefid: String): OperationResult` | 检查两端后按住鼠标拖动并释放。派发成功通常返回 `Acknowledged` |

```kotlin
page.scrollPage(deltaX = 0, deltaY = 500)
page.scroll(popupRef, deltaX = 0, deltaY = 160)
page.scroll(listRef, deltaX = 0, deltaY = 800)
val intoView = page.scrollIntoView(footerRef)
```

#### JS 模式（DOM 事件模拟）

| 方法 | 说明 |
|------|------|
| `suspend jsClick(refid: String)` | DOM `.click()` |
| `suspend jsHover(refid: String)` | DOM `mouseover` / `mouseenter` / `mousemove` 事件 |
| `suspend jsScroll(refid: String, deltaX: Int, deltaY: Int)` | DOM `.scrollBy(dx, dy)` |
| `suspend jsDrag(startRefid: String, endRefid: String)` | DOM 拖拽事件序列 |

### 交互（基于坐标，CSS 文档像素）

| 方法 | 说明 |
|------|------|
| `suspend clickByCoordinates(x: Int, y: Int): OperationResult` | 派发坐标点击，返回 `Acknowledged`。 |
| `suspend hoverByCoordinates(x: Int, y: Int)` | CDP 悬停 |
| `suspend scrollByCoordinates(x: Int, y: Int, deltaX: Int, deltaY: Int): OperationResult` | 在指定坐标发送滚轮，返回 `Acknowledged`。 |
| `suspend dragByCoordinates(startX: Int, startY: Int, endX: Int, endY: Int)` | CDP 拖拽 |

### 键盘

| 方法 | 说明 |
|------|------|
| `suspend press(key: KeyboardKey)` | 按下并释放单个按键 |
| `suspend pressKeyCombination(modifier: KeyboardKey, key: KeyboardKey)` | 组合键 |
| `suspend typeChar(char: Char)` | 键入单个字符 |
| `suspend type(text: String)` | 向已聚焦的目标逐字符发送输入。 |

### 文件上传

| 方法 | 说明 |
|------|------|
| `suspend uploadFile(refid: String, filePaths: List<String>)` | 通过 CDP `DOM.setFileInputFiles` 设置文件。不弹对话框，不需要用户手势。**仅 JVM；Android/iOS 抛 `UnsupportedOperationException`。** |
| `suspend uploadFileBySelector(selector: String, filePaths: List<String>)` | 同上，使用 CSS 选择器，不依赖 AX tree 缓存。**仅 JVM。** |

### Locator 工厂

| 方法 | 说明 |
|------|------|
| `locator("css=...")` 或 `locator("xpath=...")` | CSS/XPath 选择器，默认 CSS |
| `getByRole(role, name?)` | 按 ARIA role 定位 |
| `getByText(text, exact)` | 按文本内容定位 |
| `getByLabel(label)` | 按关联 label 定位 |
| `getByPlaceholder(text)` | 按 placeholder 定位 |
| `getByAltText(text)` | 按 alt 属性定位 |
| `getByTitle(title)` | 按 title 属性定位 |
| `getByTestId(testId)` | 按 `data-testid` 定位 |

### 新窗口与文件对话框

| 属性 | 说明 |
|------|------|
| `var onNewPage: ((url: String) -> Unit)?` | 代理到 `webView.onNewWindowRequest`。不设置时静默丢弃。 |
| `var onFileDialog: ((request: KBFileDialogRequest, callback: KBFileDialogCallback) -> Unit)?` | 代理到 `webView.onFileDialogRequest`。JVM：设置后由调用方处理；不设置时静默取消。Android/iOS：原生文件对话框。 |

---

## 4. KBLocator — 声明式定位器

`KBLocator` 延迟解析，每次操作时重新查找元素。JVM 优先使用 CDP（无 JS 注入，CSP 安全）；Android/iOS 降级为 JS。

### 坐标模式（默认）

| 方法 | 说明 |
|------|------|
| `suspend click(): OperationResult` | 物理点击元素中心，返回派发结果。 |
| `suspend hover()` | 物理悬停 |
| `suspend scroll(deltaX, deltaY): OperationResult` | 在定位元素的坐标处发送滚轮，返回派发结果。 |
| `suspend fill(value: String): OperationResult` | 点击聚焦 → 等待 100ms → JS 设值并触发事件。验证 `el.value` 是否匹配。 |
| `suspend type(text: String): OperationResult` | 点击聚焦 → Ctrl+A → Delete → 逐字符物理输入。验证 `el.value` 是否匹配。 |
| `suspend focus()` | 点击聚焦 |
| `suspend check()` | 点击复选框/单选框 |
| `suspend selectOption(value: String)` | 点击下拉框 → 点击匹配项 |
| `suspend press(key: KeyboardKey)` | 点击聚焦 → 物理按键 |
| `suspend pressKeyCombination(modifier, key)` | 点击聚焦 → 物理组合键 |

### JS 模式

| 方法 | 说明 |
|------|------|
| `suspend jsClick()` | DOM `.click()` |
| `suspend jsHover()` | DOM `mouseover`、`mouseenter`、`mousemove` 事件 |
| `suspend jsScroll(deltaX, deltaY)` | DOM `.scrollBy(dx, dy)` |
| `suspend jsFill(value: String): OperationResult` | JS `.focus()` → 等待 100ms → JS 设值。验证 `el.value` 是否匹配。 |
| `suspend jsType(text: String): OperationResult` | JS `.focus()` → Ctrl+A → Delete → 物理按键。验证 `el.value` 是否匹配。 |
| `suspend jsFocus()` | DOM `.focus()` |
| `suspend jsCheck()` | JS 设 checked + 触发 change 事件 |
| `suspend jsSelectOption(value: String)` | JS 设下拉框值 + 触发 change 事件 |
| `suspend jsPress(key: KeyboardKey)` | JS 聚焦 → 物理按键 |
| `suspend jsPressKeyCombination(modifier, key)` | JS 聚焦 → 物理组合键 |

### 查询方法

| 方法 | 说明 |
|------|------|
| `suspend isVisible(): Boolean` | 元素是否可见 |
| `suspend getText(): String` | 获取元素文本 |
| `suspend getAttribute(name: String): String?` | 获取属性值 |
| `suspend count(): Int` | 匹配元素数量 |
| `suspend boundingBox(): Rect?` | 包围盒（CSS 文档像素） |

### 链式过滤

| 方法 | 说明 |
|------|------|
| `filter(predicate: (LocateResult) -> Boolean): KBLocator` | 过滤匹配结果 |
| `nth(index: Int): KBLocator` | 取第 n 个（0-indexed，-1 = 最后一个） |
| `first(): KBLocator` | 取第一个 |
| `last(): KBLocator` | 取最后一个 |

---

## 5. 操作结果

| 类型 | 字段 | 含义 |
|---|---|---|
| `OperationResult.Success` | `action`、`verified`、`detail` | `success=true`。ref 点击的验证只覆盖按下前的目标命中，业务结果可用 `readElement` 或 `debug.inspect()` 确认。出现原生弹窗时会返回 `verified=false`，可通过 `debug.respondDialog` 应答 |
| `OperationResult.Failure` | `action`、`reason`、`recoverable` | `success=false`，例如 `click intercepted by div#overlay` |
| `OperationResult.Acknowledged` | `success=true` | 操作已派发，未验证命中或效果。坐标点击、坐标滚轮及通常的 ref 拖拽使用此返回值 |

```kotlin
val result = page.click(ref)
when (result) {
    is OperationResult.Failure -> println(result.reason)
    is OperationResult.Success -> println(result.detail)
    OperationResult.Acknowledged -> println("已派发")
}
```

滚动结果的 `detail` 例如 `scrolled dx=0.0 dy=160.0`。到边界或目标不能滚动时使用 `unchanged dx=0.0 dy=0.0`。原生对话框可通过 `page.debug.enable()` 启用捕获，再用 `page.debug.inspect().activeDialog` 查询，然后调用 `page.debug.respondDialog(...)` 应答。JBR 25.0.4.1 上的结果见 [macOS 弹窗测试](Desktop_Automation.md#jcef-remote-mode)。

---

## 6. 数据结构

### AxNode

所有坐标均为 **CSS 文档像素**。

```kotlin
data class AxNode(
    val refid: String,          // 节点唯一 ID（操作时使用，如 page.click("r12")）
    val tagName: String,        // HTML 标签名
    val role: String,           // ARIA role
    val id: String,             // DOM id 属性
    val className: String,      // CSS class
    val text: String,           // 节点文本内容
    val isVisible: Boolean,     // 抓取时有可用的可见矩形
    val x: Int,                 // 左上角 X（CSS 文档像素）
    val y: Int,                 // 左上角 Y（CSS 文档像素）
    val width: Int,             // 宽度
    val height: Int,            // 高度
    val centerX: Int,           // 中心点 X（CSS 文档像素）
    val centerY: Int,           // 中心点 Y（CSS 文档像素）
    val childCount: Int,        // 子节点数量
    val attributes: Map<String, String>,
    val iframeSrc: String?,
    val selector: String,       // 动态生成的唯一 CSS 选择器，每次 snapshot() 重新生成
    val occludedBy: String?,    // 采集时的中心点遮挡标识，可能是 ref 或 backend:<id>
    val nodeId: String,
    val childIds: List<String>,
    val backendNodeId: Long?,
    val documentBackendNodeId: Long?,
    val documentLoaderId: String?,
    val ignored: Boolean,
    val state: Map<String, String>,
    val hint: String?
)
```

`childIds` 使用原始树中节点的 `refid`，`nodeId` 是浏览器的 AX ID。`state` 包含采集到的 AX 状态和滚动等提示。原始节点可能被 YAML 过滤。


### AxTreeData

```kotlin
data class AxTreeData(
    val url: String,
    val innerWidth: Int,
    val innerHeight: Int,
    val scrollX: Int,
    val scrollY: Int,
    val documentWidth: Int,
    val documentHeight: Int,
    val devicePixelRatio: Double,
    val totalElements: Int,
    val visibleElements: Int,
    val hiddenElements: Int,
    val iframeCount: Int,
    val nodes: List<AxNode>
)
```

### SnapshotMode 枚举

```kotlin
enum class SnapshotMode {
    VIEWPORT,  // 视口内紧凑序列化，适合 AI 消费
    CLEAN      // 全页面紧凑序列化，清洗语义树并允许视口外节点
}
```

### SnapshotResult

```kotlin
data class SnapshotResult(
    val yaml: String,
    val rawTree: AxTreeData,
    val text: String
)
```

### KeyboardKey 枚举

```kotlin
enum class KeyboardKey {
    ENTER, TAB, ESCAPE, BACKSPACE, DELETE,
    ARROW_UP, ARROW_DOWN, ARROW_LEFT, ARROW_RIGHT,
    SHIFT, CONTROL, ALT, META,
    SPACE, HOME, END, PAGE_UP, PAGE_DOWN, INSERT,
    F1, F2, F3, F4, F5, F6, F7, F8, F9, F10, F11, F12,
    A, C, V, X, S, Z
}
```

### KBScreenshot

`webView.takeScreenshot()` 的返回值。

```kotlin
data class KBScreenshot(
    val imageData: ByteArray,  // PNG 编码的图片字节
    val width: Int,            // CSS 像素宽
    val height: Int            // CSS 像素高
) {
    val base64: String         // imageData 的 Base64 编码（lazy）
}
```

### 其他数据类

```kotlin
data class Rect(val x: Int, val y: Int, val width: Int, val height: Int)

data class Diagnostics(
    val errorCode: Int,
    val description: String,
    val failingUrl: String
)
```

### LoadingState

```kotlin
sealed interface LoadingState {
    data object Initializing : LoadingState  // WebView 刚创建
    data object Loading : LoadingState       // 加载中
    data object Finished : LoadingState      // 加载完成
    data class Error(                        // 加载失败
        val errorCode: Int,
        val description: String,
        val failingUrl: String
    ) : LoadingState
}
```

### KBProfile

```kotlin
data class KBProfile(val profileId: String, val storageDir: String)
```

用于 `KBWebView`，为每个实例隔离浏览器数据。`KBrowser.newPage()` 内部自动管理 Profile。

---

## 7. 回调接口

### KBWebViewClient

```kotlin
interface KBWebViewClient {
    fun onPageStarted(url: String)
    fun onPageFinished(url: String)
    fun onReceivedError(error: Diagnostics)
}
```

### KBWebChromeClient

```kotlin
interface KBWebChromeClient {
    fun onJsAlert(url: String, message: String, callback: JsResultCallback)
    fun onJsConfirm(url: String, message: String, callback: JsResultCallback)
    fun onJsPrompt(url: String, message: String, defaultValue: String?, callback: JsPromptResultCallback)
    fun onPermissionRequest(request: PermissionRequest)
}
```

---

## 8. 调试工具

### showScreenshotPreview

```kotlin
fun showScreenshotPreview(bytes: ByteArray)
```

在 JVM 弹出独立 Swing 预览窗口展示截图。窗口尺寸固定为图片分辨率（1:1，不可缩放）；鼠标在图片上移动时，**光标右下方实时绘制坐标标签 `(x, y)`**（CSS 文档像素，靠近边缘时自动翻转方向），并叠加半透明十字准线。标题栏显示图片分辨率与操作提示。**仅 JVM 有效，Android/iOS 为空操作。**

### JcefChecker

```kotlin
object JcefChecker {
    val isJcefAvailable: Boolean
}
```

检测当前 JDK 是否为包含 JCEF 的 JetBrains Runtime。`KBWebView` Composable 内部检查此值，若为 `false` 则显示提示文字。

---

## 9. 调试 API（KBDebug）

`KBDebug` 接口通过 CDP 提供查询式诊断，专为 AI/MCP toolcall 设计——每个方法直接返回数据，无需订阅事件流。通过 `webView.debug` 或 `page.debug` 访问。

### KBDebug

```kotlin
interface KBDebug {
    fun enable()
    fun disable()
    val isEnabled: Boolean
    suspend fun inspect(): PageInspection
    suspend fun respondDialog(accept: Boolean, promptText: String? = null): Boolean
    suspend fun snapshot(): DebugSnapshot
    suspend fun getResponseBody(requestId: String): String?
}
```

| 方法 | 说明 |
|------|------|
| `enable()` | 开始追踪 console 错误、JS 异常、网络请求、导航和弹框。JS 弹框被拦截（不弹原生窗口），通过 `respondDialog()` 处理。崩溃时自动 reload 恢复。幂等。 |
| `disable()` | 停止追踪，释放 CDP 资源，自动关闭未处理的弹框。 |
| `isEnabled` | debug 模式是否激活。 |
| `inspect()` | **核心查询**：自上次 `inspect()` 以来发生了什么？返回导航状态、活跃弹框、错误列表、XHR/Fetch 请求。隐式 checkpoint——下次只返回新事件。 |
| `respondDialog(accept, promptText?)` | 响应当前 JS 弹框（alert/confirm/prompt）。有弹框且已处理返回 `true`。 |
| `snapshot()` | 获取页面健康快照：JS 堆内存、DOM 节点数、错误计数、崩溃状态。用于周期性监控（操作后查询用 `inspect()`）。 |
| `getResponseBody(requestId)` | 按 `requestId`（来自 `PageInspection.requests`）获取网络响应体。CDP 内部有缓存淘汰，请求完成后尽快调用。 |

### PageInspection

`inspect()` 的返回值——回答"自上次检查以来发生了什么？"：

```kotlin
data class PageInspection(
    val currentUrl: String,
    val navigated: Boolean,           // URL 是否变了？
    val activeDialog: DialogInfo?,    // 有弹框挡着？
    val errors: List<PageError>,      // console error + JS 异常 + 失败请求 + 崩溃
    val requests: List<RequestSummary>  // 仅 XHR/Fetch（过滤字体/图片/CSS 噪音）
)

data class DialogInfo(
    val type: DialogType,             // ALERT, CONFIRM, PROMPT, BEFOREUNLOAD
    val message: String,
    val defaultPrompt: String? = null
)

data class PageError(
    val type: String,     // "console_error" | "js_exception" | "network_failed" | "render_crash"
    val message: String
)

data class RequestSummary(
    val requestId: String,  // 给 getResponseBody() 用
    val method: String,
    val url: String,
    val status: Int?,
    val failed: Boolean = false
)
```

### 使用示例

```kotlin
webView.debug.enable()

// AI 自动化循环
page.click(refid)
val insp = webView.debug.inspect()

// 1. 有弹框挡着？
if (insp.activeDialog != null) {
    println("弹框: ${insp.activeDialog!!.type} ${insp.activeDialog!!.message}")
    webView.debug.respondDialog(accept = true)
}

// 2. 页面跳转了？
if (insp.navigated) {
    println("导航到: ${insp.currentUrl}")
    val snap = page.snapshot()  // 重新读 DOM
}

// 3. 出错了？
insp.errors.forEach { println("[${it.type}] ${it.message}") }

// 4. 查看 API 请求
insp.requests.forEach { println("${it.method} ${it.status} ${it.url}") }

// 5. 获取响应体
val body = webView.debug.getResponseBody(insp.requests.first().requestId)

webView.debug.disable()
```

### 平台支持

| 平台 | 实现 |
|------|------|
| JVM | 完整 CDP 支持，通过 `CefDevToolsClient`（进程内，无需远程调试端口） |
| Android/iOS | `KBDebugNoop` — `inspect()` 返回空，`respondDialog()` 返回 false，其他方法返回 null/空 |

### 启动时序

`enable()` 启动一个后台守护线程，等待最多 15 秒原生浏览器创建完成后绑定 CDP 监听。`enable()` 后约需 1-2 秒 `inspect()` 才有数据。
