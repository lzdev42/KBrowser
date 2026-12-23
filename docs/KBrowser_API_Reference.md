# KBrowser API Reference

> [← Back to README](../README.md)

English | [简体中文](KBrowser_API_Reference_zh.md)

> **Coordinate System**: All coordinates in this documentation are in **CSS document pixels**. Screenshot coordinates align 1:1 with interaction coordinates.

---

## 1. Quick Start

> Dependency setup and JBR configuration (JVM args + Gradle daemon JVM): see [Quick Start in README](../README.md#quick-start).

> Show a page with `KBWebView` ([§ 2](#2-kbwebview--ui-component-layer)); operate on it with `KBPage` ([§ 3](#3-kbpage--automation-layer)). For display + automation on the same view, mount `page.webView` in the `KBWebView` Composable.

JVM platform must be initialized before calling `application {}`:

```kotlin
import xyz.kbrowser.webview.KBrowser
import xyz.kbrowser.webview.initializeKBrowser
import androidx.compose.ui.window.application

fun main() {
    // 1. Configure storage path and rendering mode
    KBrowser.initializeConfig(
        storageDir = "/path/to/cache",
        useOsr = true   // default
    )

    // 2. Initialize JCEF engine (must be called before any UI initialization)
    kotlinx.coroutines.runBlocking {
        initializeKBrowser()
    }

    // 3. Start Compose application
    application {
        Window(onCloseRequest = ::exitApplication) {
            App()
        }
    }
}
```

### KBrowser Object

| Method / Property | Description |
|-------------------|-------------|
| `KBrowser.initializeConfig(storageDir: String?, useOsr: Boolean = true)` | Configures storage directory and rendering mode. Must be called before `initializeKBrowser()` and `newPage()`. `useOsr` determines the rendering mode (see Rendering Modes section in README) and cannot be changed after initialization. |
| `KBrowser.newPage(profile: KBProfile? = null, viewportWidth: Int? = null, viewportHeight: Int? = null): KBPage` | Creates a page. Without viewport args: meant to be mounted in the `KBWebView` Composable; render size is controlled by the Compose `modifier`. With viewport args (e.g. 1280×720): the page is not attached to any UI and renders off-screen at a fixed size, for background automation (screenshots, CDP, AX Tree). Navigation is done via `page.loadUrl(url)` (suspend, returns when loaded). |
| `KBrowser.pages: StateFlow<List<KBPage>>` | Reactive stream of all currently open pages. |
| `KBrowser.getPages(): List<KBPage>` | Synchronously returns a snapshot of all currently open pages. |
| `KBrowser.shutdown()` | Closes all pages and performs global resource cleanup. |

---

## 2. KBWebView — UI Component Layer

`KBWebView` is a platform-independent interface representing a pure WebView rendering instance. It is created using `rememberKBWebView(initialUrl, profile?)` and rendered using the `@Composable KBWebView` component. The optional `profile` parameter accepts a `KBProfile` to isolate cookies and cache for that WebView instance.

### StateFlows

| Property | Type | Description |
|----------|------|-------------|
| `currentUrl` | `StateFlow<String?>` | Current page URL |
| `currentTitle` | `StateFlow<String?>` | Current page title |
| `loadingState` | `StateFlow<LoadingState>` | Loading state — sealed interface: `Initializing` / `Loading` / `Finished` / `Error(errorCode, description, failingUrl)` |
| `progress` | `StateFlow<Float>` | Loading progress (0.0f to 1.0f) |
| `canGoBack` | `StateFlow<Boolean>` | Whether backward navigation is available |
| `canGoForward` | `StateFlow<Boolean>` | Whether forward navigation is available |

### Navigation Methods

| Method | Description |
|--------|-------------|
| `loadUrl(url: String)` | Loads the specified URL |
| `loadHtml(html: String)` | Loads the HTML string |
| `reload()` | Reloads the current page |
| `stopLoading()` | Stops current loading |
| `goBack()` | Navigates backward |
| `goForward()` | Navigates forward |

### JS Interaction (Native <-> Web)

KBrowser provides two Web-to-Native communication mechanisms:

| Method | Description |
|--------|-------------|
| `evaluateJavascript(script, callback?)` | Evaluates Javascript from Kotlin, optionally returning the result via callback. |
| `registerJsCallback(name, callback)` | **One-way (Fire-and-Forget)**: Registers a callback. JS calls it via `window.<name>(data)`. No return value. |
| `unregisterJsCallback(name)` | Unregisters a JS callback. |
| `registerJsHandler(name, handler)` | **Two-way (Request-Response)**: Registers a handler that returns a String. Injected as a Promise-based function in JS. JS can call `await window.<name>(data)`. |
| `unregisterJsHandler(name)` | Unregisters a JS handler. |

> **Note**: Handlers execute on background threads. Do not operate UI directly inside handlers.

### Lifecycle & Others

| Method | Description |
|--------|-------------|
| `clearCacheAndCookies()` | Clears cache and cookies of the current Profile |
| `destroy()` | Destroys the WebView and releases resources |
| `setWebViewClient(client?)` | Sets callback for page loading events |
| `setWebChromeClient(client?)` | Sets callback for JS dialogs / permissions |
| `suspend takeScreenshot(): KBScreenshot?` | Takes screenshot via CDP, returning a [KBScreenshot](#6-data-structures) (CSS-pixel sized, DPR-scaled) |
| `var backgroundColor: Color` | Web page background color, default black. On JVM, sets both the outer Swing container and the CEF rendering layer; no-op on Android/iOS |
| `val debug: KBDebug` | CDP debug API (see [Debug API](#9-debug-api-kbdebug)) |
| `var onNewWindowRequest: ((url: String) -> Unit)?` | Callback for new tab/window requests; silently discarded if null |
| `setInteractionLocked(locked: Boolean)` | Desktop OSR automation overlay. Locking shows an animated edge with Stop Task and Take Over buttons, and blocks user input inside the browser while CDP continues. |
| `updateMouseTrail(viewportX: Int, viewportY: Int)` | Updates the indicator on the locked overlay in viewport CSS pixels. Ref and coordinate pointer operations update it automatically. |
| `var onFileDialogRequest: ((request: KBFileDialogRequest, callback: KBFileDialogCallback) -> Unit)?` | Callback for file dialog requests. When set, file selection is delegated to the caller; when not set, file dialogs are silently cancelled. |

On desktop OSR, import `xyz.kbrowser.webview.setInteractionLocked` and call `page.setInteractionLocked(true, onStop = { … }, onTakeover = { … })`. Stop Task invokes `onStop` and Take Over invokes `onTakeover`. Each callback can suspend. Successful completion releases the input lock, and failure keeps it locked and offers a retry. Stop Task is disabled when no stop callback is provided. Pass `text = AutomationOverlayText(...)` to supply the status, button, pending, failure, and disabled-tooltip text from the host’s localization resources.

On desktop, `page.isAutomationActive` reflects the interaction lock. Native JavaScript `alert()` is suppressed while automation is active, including on background OSR pages and in windowed mode.

### Composable Usage Example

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

## 3. KBPage — Automation Layer

**Desktop remote control and automation** use the public `KBPage` API. Configure the [application JVM flags](Desktop_Automation.md#configure-the-application-jvm) and initialize KBrowser before creating a page. Use `page.debug.enable()` for diagnostics and native JavaScript dialogs. OSR defaults to Remote CEF. Set `-Dkbrowser.jcef.remote=false` to use Local CEF with OSR. To show Stop Task and Take Over, mount an OSR page and call `setInteractionLocked`.

### Markdown and PDF export on desktop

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

`KBMarkdown.toHtml(markdown, css)` returns a complete HTML document as a string. It supports CommonMark and GitHub-style tables, escapes embedded HTML, and optionally appends caller-provided CSS to its stylesheet. It needs no browser initialization.

`KBPdf.fromHtml(html, fonts)` is a suspend function that prints a trusted HTML document or fragment to PDF bytes. The HTML can come from `KBMarkdown.toHtml` or the caller's own renderer. Control print layout with the HTML stylesheet, including `@page` for paper size and margins. PDF export requires initialized KBrowser with OSR enabled.

PDF export waits for the document load, fonts, images, and the SVGs in standard `.mermaid` containers. For content mounted asynchronously, pass a CSS selector that exists only when rendering is ready, for example `KBPdf.fromHtml(html, waitForSelector = "[data-pdf-ready]")`. This selector takes the place of automatic Mermaid detection. If readiness takes more than 30 seconds after navigation completes, export fails with a timeout.

`fonts` is optional. Its keys are the family names used by CSS and its values are font file bytes, such as TTF, OTF, or WOFF2. The custom HTML in this example references `'Report Mongolian'` in its styles. KBrowser loads the supplied fonts before printing. Installed fonts can be used from CSS without passing bytes.

`KBPage` is the coroutine-based desktop JVM automation API. Create it with `KBrowser.newPage()`. Use [KBWebView](#2-kbwebview--ui-component-layer) to host web content on mobile.

Run `./gradlew :desktopApp:verifyDesktopSdk :desktopApp:verifyDesktopSdkWindowed` with a JCEF-enabled JBR to verify both render modes. The windowed task requires a desktop and opens a test window. On JVM, the read-only `page.isOSR` (KBrowser 0.2.3+) reports the actual render mode, including startup fallback. The remote JCEF switch controls the process mode and is available with OSR. The Demo MCP server is an optional AI test harness.

### Properties

| Property | Type | Description |
|----------|------|-------------|
| `uuid` | `String` | Unique string ID generated at creation |
| `webView` | `KBWebView` | The underlying WebView instance |
| `backgroundColor` | `Color` | Read or set the page background |
| `debug` | `KBDebug` | CDP debug API, delegated to the underlying WebView (see [Debug API](#9-debug-api-kbdebug)) |

### StateFlows

Read `currentUrl`, `currentTitle`, `loadingState`, and `progress` through `page.webView`.

### Navigation

| Method | Description |
|--------|-------------|
| `suspend loadUrl(url: String)` | Loads the URL and suspends until `onPageFinished`. Cancelling calls `stopLoading()`. |
| `suspend reload()` | Reloads the page and waits for completion. Take a fresh snapshot before using refs |
| `suspend goBack(timeoutMs: Long = 15_000)` | Goes back and waits for the page. Throws on timeout or absent history |
| `suspend waitFor(text, textGone, urlPattern, timeoutMs = 10_000, selector = null, state = "visible")` | Waits for all supplied conditions. CSS states are `visible`, `hidden`, `attached`, and `detached`. Supply at least one condition. Throws on timeout |
| `suspend evaluateJavascript(script: String): String` | Evaluates Javascript, returns result as string |
| `suspend clearCacheAndCookies()` | Clears cache and cookies |
| `suspend screenshot(): ByteArray?` | CDP screenshot, PNG bytes in CSS pixel size |
| `close()` | Destroys the underlying WebView |

### Interaction Lock & Visual Feedback

| Method | Description |
|--------|-------------|
| `setInteractionLocked(locked: Boolean)` | Desktop OSR automation overlay. Locking shows an animated edge with Stop Task and Take Over buttons, and blocks user input inside the browser while CDP continues. |
| `updateMouseTrail(viewportX: Int, viewportY: Int)` | Updates the indicator on the locked overlay in viewport CSS pixels. Ref and coordinate pointer operations update it automatically. |

### Snapshots and live reads

| Method | Return value and usage |
|---|---|
| `suspend snapshot(mode: SnapshotMode = SnapshotMode.VIEWPORT): SnapshotResult` | Returns `text: String`, `yaml: String`, and `rawTree: AxTreeData` from the same capture |
| `suspend snapshot(mode: SnapshotMode, options: SnapshotOptions): SnapshotResult` | Applies the options below to both text formats. The raw tree still comes from the same capture |
| `suspend readPage(format = PageReadFormat.MARKDOWN, selector = null, maxCharacters = 80_000): PageReadResult` | Reads rendered page content for AI agents as Markdown or plain text. Returns URL, title, content, and a truncation flag |
| `suspend readElement(refid: String, attribute: String? = null): JsonObject` | Reads the current DOM element for a snapshot ref. See the fields below |
| `AxTreeData.getCleanedAxTree(): AxTreeData` | Filters visible nodes whose boxes intersect the viewport and recomputes counts for the debug overlay |
| `AxTreeData.toYamlSnapshot(mode, options)`, `AxTreeData.toTextSnapshot(mode, options)` | Serializes a previously captured tree. Use `KBPage.snapshot` for CSS subtree scoping |

`VIEWPORT` includes nodes whose boxes intersect the viewport and their semantic context. `CLEAN` also includes off-screen nodes. Both modes clean the accessibility tree and emit refs for controls and selected semantic nodes.

| `SnapshotOptions` field | Default | Effect |
|---|---|---|
| `compact` | `true` | Omits empty branches |
| `interactive` | `false` | Keeps ref-bearing nodes, including scrollable containers and selected heading or table nodes |
| `depth` | `null` | Maximum output depth, with roots at depth 0 |
| `selector` | `null` | Restricts output to the first matching CSS subtree on JVM/CDP |
| `urls` | `false` | Includes available `href` attributes |
| `maxCharacters` | `null` | Omits whole nodes when over budget and marks the output with `truncated: true` |

Use `result.text` for agents. It shows one node per line, for example `- button "Submit" [ref=r23] [occludedBy=backend:314]`. Use `result.yaml` to inspect the same projected tree in YAML, or `result.rawTree` for programmatic access.

YAML includes `url`, viewport dimensions, page scroll offsets, and `nodes`. `CLEAN` adds document dimensions. A node can include `role`, `refid`, `text`, AX state fields, `hint`, `occludedBy`, and `children`. YAML state values are strings, such as `checked: "true"`. `occludedBy` reports the blocker at the node's center when sampled. It can refer to a withheld ref or a `backend:<id>` marker. Clicks check the live hit point again.

`readPage()` reads the live main document and uses its current session and client-rendered content. It prefers a main landmark or article. Pass a CSS selector to read the first matching subtree. `PageReadFormat.MARKDOWN` preserves headings, lists, links, and code blocks. Use `PageReadFormat.TEXT` for text without Markdown syntax. Only content already rendered in the DOM is available.

`readElement` returns `tag`, `text`, `value`, `checked`, `disabled`, `attribute`, and `rect`. The value, checked state, and requested attribute can be null. The checked state can be a native Boolean or an ARIA state string. The rectangle has `x`, `y`, `width`, and `height` in CSS viewport pixels.

```kotlin
val result = page.snapshot(
    SnapshotMode.CLEAN,
    SnapshotOptions(interactive = true, selector = "#checkout")
)
println(result.text)
val ref = result.rawTree.nodes.single { !it.ignored && it.role == "button" && it.text == "Checkout" }.refid
println(page.readElement(ref))
val click = page.click(ref)
println(click)
```

### Ref-based interaction

Call `snapshot()` first and use refs from the current page. A new document gets new refs. Missing or ambiguous stale refs throw `ElementNotFoundException`.

| Method | Return value and usage |
|---|---|
| `suspend click(refid: String): OperationResult` | On JVM, resolves the live DOM node, scrolls, measures, and checks the hit point before dispatching CDP pointer input. Read page state to confirm the business outcome |
| `suspend hover(refid: String)` | Moves the pointer to the current hit point |
| `suspend scroll(refid: String, deltaX: Int, deltaY: Int): OperationResult` | Scrolls the specified element and reports the actual `dx/dy`. A scroll boundary returns a successful `unchanged` result |
| `suspend scrollPage(deltaX: Int, deltaY: Int): OperationResult` | Scrolls the main document and reports the actual `dx/dy` |
| `suspend scrollIntoView(refid: String): OperationResult` | Scrolls the element into view. On success, `detail` contains the post-scroll rectangle as JSON |
| `suspend drag(startRefid: String, endRefid: String): OperationResult` | Checks both endpoints, moves with the button held, and releases it. A normal dispatch returns `Acknowledged` |

```kotlin
page.scrollPage(deltaX = 0, deltaY = 500)
page.scroll(popupRef, deltaX = 0, deltaY = 160)
page.scroll(listRef, deltaX = 0, deltaY = 800)
val intoView = page.scrollIntoView(footerRef)
```

#### JS Mode (DOM Event Simulation)

| Method | Description |
|--------|-------------|
| `suspend jsClick(refid: String)` | DOM `.click()` |
| `suspend jsHover(refid: String)` | DOM `mouseover` / `mouseenter` / `mousemove` events |
| `suspend jsScroll(refid: String, deltaX: Int, deltaY: Int)` | DOM `.scrollBy(dx, dy)` |
| `suspend jsDrag(startRefid: String, endRefid: String)` | DOM drag event sequence |

### Interaction (Coordinates-based, CSS document pixels)

| Method | Description |
|--------|-------------|
| `suspend clickByCoordinates(x: Int, y: Int): OperationResult` | Dispatches a coordinate click and returns `Acknowledged`. |
| `suspend hoverByCoordinates(x: Int, y: Int)` | CDP hover |
| `suspend scrollByCoordinates(x: Int, y: Int, deltaX: Int, deltaY: Int): OperationResult` | Sends wheel input at the coordinates and returns `Acknowledged`. |
| `suspend dragByCoordinates(startX: Int, startY: Int, endX: Int, endY: Int)` | CDP drag sequence |

### Keyboard

| Method | Description |
|--------|-------------|
| `suspend press(key: KeyboardKey)` | Presses and releases a single key |
| `suspend pressKeyCombination(modifier: KeyboardKey, key: KeyboardKey)` | Key combination, e.g. `Ctrl+A` |
| `suspend typeChar(char: Char)` | Types a single character |
| `suspend type(text: String)` | Types characters into the focused element. The caller manages focus. |

### File Upload

| Method | Description |
|--------|-------------|
| `suspend uploadFile(refid: String, filePaths: List<String>)` | Sets files on `input[type=file]` via CDP `DOM.setFileInputFiles`. No dialog, no user gesture needed. **JVM only; throws `UnsupportedOperationException` on Android/iOS.** |
| `suspend uploadFileBySelector(selector: String, filePaths: List<String>)` | Same as above but uses CSS selector directly, not dependent on AX tree cache. **JVM only.** |

### Locator Factory

| Method | Description |
|--------|-------------|
| `locator("css=...")` or `locator("xpath=...")` | CSS/XPath locator, defaults to CSS |
| `getByRole(role, name?)` | Locates by ARIA role, optional name filter |
| `getByText(text, exact)` | Locates by text content |
| `getByLabel(label)` | Locates by associated label |
| `getByPlaceholder(text)` | Locates by placeholder attribute |
| `getByAltText(text)` | Locates by alt attribute |
| `getByTitle(title)` | Locates by title attribute |
| `getByTestId(testId)` | Locates by `data-testid` attribute |

### New Window & File Dialog

| Property | Description |
|----------|-------------|
| `var onNewPage: ((url: String) -> Unit)?` | Delegates to `webView.onNewWindowRequest`. Silently discarded if null. |
| `var onFileDialog: ((request: KBFileDialogRequest, callback: KBFileDialogCallback) -> Unit)?` | Delegates to `webView.onFileDialogRequest`. JVM: set to handle file selection; not set: silently cancelled. Android/iOS: native file dialog. |

---

## 4. KBLocator — Declarative Locator

`KBLocator` evaluates lazily, re-finding elements for every action. JVM platform prefers CDP (no JS injection, CSP-safe); Android/iOS falls back to JS.

### Coordinate Mode (Default)

| Method | Description |
|--------|-------------|
| `suspend click(): OperationResult` | Dispatches a click at the element's center. |
| `suspend hover()` | Physical hover |
| `suspend scroll(deltaX, deltaY): OperationResult` | Dispatches wheel input at the element's coordinates. |
| `suspend fill(value: String): OperationResult` | Click to focus → wait 100ms → set value via JS and fire events. Verifies `el.value` matches. |
| `suspend type(text: String): OperationResult` | Click to focus → Ctrl+A → Delete → character-by-character physical input. Verifies `el.value` matches. |
| `suspend focus()` | Click to focus |
| `suspend check()` | Click on checkbox/radio |
| `suspend selectOption(value: String)` | Click dropdown → click matching option |
| `suspend press(key: KeyboardKey)` | Click to focus → physical keystroke |
| `suspend pressKeyCombination(modifier, key)` | Click to focus → physical modifier+key |

### JS Mode

| Method | Description |
|--------|-------------|
| `suspend jsClick()` | DOM `.click()` |
| `suspend jsHover()` | DOM `mouseover`, `mouseenter`, `mousemove` events |
| `suspend jsScroll(deltaX, deltaY)` | DOM `.scrollBy(dx, dy)` |
| `suspend jsFill(value: String): OperationResult` | JS `.focus()` → wait 100ms → set value via JS. Verifies `el.value` matches. |
| `suspend jsType(text: String): OperationResult` | JS `.focus()` → Ctrl+A → Delete → physical keystrokes. Verifies `el.value` matches. |
| `suspend jsFocus()` | DOM `.focus()` |
| `suspend jsCheck()` | JS: set checked + fire change event |
| `suspend jsSelectOption(value: String)` | JS: set dropdown value + fire change event |
| `suspend jsPress(key: KeyboardKey)` | JS focus → physical keystroke |
| `suspend jsPressKeyCombination(modifier, key)` | JS focus → physical modifier+key |

### Query Methods

| Method | Description |
|--------|-------------|
| `suspend isVisible(): Boolean` | Whether the element is visible |
| `suspend getText(): String` | Gets text content |
| `suspend getAttribute(name: String): String?` | Gets attribute value |
| `suspend count(): Int` | Number of matching elements |
| `suspend boundingBox(): Rect?` | Bounding box in CSS document pixels |

### Chainable Filters

| Method | Description |
|--------|-------------|
| `filter(predicate: (LocateResult) -> Boolean): KBLocator` | Further filters matched results |
| `nth(index: Int): KBLocator` | Selects the n-th match (0-indexed, -1 = last) |
| `first(): KBLocator` | Selects the first match |
| `last(): KBLocator` | Selects the last match |

---

## 5. Operation Results

| Type | Fields | Meaning |
|---|---|---|
| `OperationResult.Success` | `action`, `verified`, `detail` | `success=true`. Ref click verification covers the hit check before pressing. Use `readElement` or `debug.inspect()` to read the page's resulting state. A native dialog interruption sets `verified=false` and can be answered through `debug.respondDialog` |
| `OperationResult.Failure` | `action`, `reason`, `recoverable` | `success=false`. One example is `click intercepted by div#overlay` |
| `OperationResult.Acknowledged` | `success=true` | Input was dispatched without result verification. Used for coordinate clicks, coordinate wheel events, and normal ref drags |

```kotlin
when (val result = page.click(ref)) {
    is OperationResult.Failure -> println(result.reason)
    is OperationResult.Success -> println(result.detail)
    OperationResult.Acknowledged -> println("Input dispatched")
}
```

A scroll result can report `scrolled dx=0.0 dy=160.0`. At a boundary or on an element that cannot scroll, it reports `unchanged dx=0.0 dy=0.0`. Enable native dialog capture with `page.debug.enable()`, read `page.debug.inspect().activeDialog`, then call `page.debug.respondDialog(...)`. See the [macOS dialog test results](Desktop_Automation.md#jcef-remote-mode) for JBR 25.0.4.1.

---

## 6. Data Structures

### AxNode

All coordinates are in **CSS document pixels**.

```kotlin
data class AxNode(
    val refid: String,          // Unique node ID for interactions (e.g. page.click("r12"))
    val tagName: String,        // HTML tag name
    val role: String,           // ARIA role
    val id: String,             // DOM id attribute
    val className: String,      // CSS class
    val text: String,           // Node text content
    val isVisible: Boolean,     // Whether visible in viewport
    val x: Int,                 // Top-left X (CSS document pixels)
    val y: Int,                 // Top-left Y (CSS document pixels)
    val width: Int,             // Width
    val height: Int,            // Height
    val centerX: Int,           // Center X (CSS document pixels)
    val centerY: Int,           // Center Y (CSS document pixels)
    val childCount: Int,        // Number of children
    val attributes: Map<String, String>,
    val iframeSrc: String?,
    val selector: String,       // Dynamic unique CSS selector, regenerated on every snapshot()
    val occludedBy: String?,    // refid of the element occluding this node's center, or null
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

`childIds` link to node `refid` values in the raw tree, while `nodeId` is the browser AX ID. `state` carries AX properties and hints such as scrollability. YAML can omit raw nodes.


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

### SnapshotMode Enum

```kotlin
enum class SnapshotMode {
    VIEWPORT,  // Viewport-only compact serialization, suitable for AI consumption
    CLEAN      // Full-page compact serialization, includes off-viewport nodes in the cleaned semantic tree
}
```

### SnapshotResult

```kotlin
data class SnapshotResult(
    val yaml: String,
    val rawTree: AxTreeData,
    val text: String // Raw data from the same fetch
)
```

### KeyboardKey Enum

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

The return value of `webView.takeScreenshot()`.

```kotlin
data class KBScreenshot(
    val imageData: ByteArray,  // PNG-encoded image bytes
    val width: Int,            // width in CSS pixels
    val height: Int            // height in CSS pixels
) {
    val base64: String         // Base64 of imageData (lazy)
}
```

### Other Data Classes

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
    data object Initializing : LoadingState
    data object Loading : LoadingState
    data object Finished : LoadingState
    data class Error(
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

Used with `KBWebView` for isolated browser data per instance. `KBrowser.newPage()` manages its own profile internally.

---

## 7. Callbacks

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

## 8. Debug Utilities

### showScreenshotPreview

```kotlin
fun showScreenshotPreview(bytes: ByteArray)
```

On JVM, opens a standalone Swing preview window displaying the screenshot. The window is sized 1:1 to the image (non-resizable); moving the mouse over the image **renders a coordinate label `(x, y)` to the lower-right of the cursor** (CSS document pixels; flips direction near edges) plus a translucent crosshair. The title bar shows the image dimensions and a usage hint. **JVM only; no-op on Android/iOS.**

### JcefChecker

```kotlin
object JcefChecker {
    val isJcefAvailable: Boolean
}
```

Checks whether the current JDK is JetBrains Runtime with JCEF support. The `KBWebView` Composable checks this internally and shows an error message when `false`.

---

## 9. Debug API (KBDebug)

The `KBDebug` interface provides query-based diagnostics for AI-driven browser automation via CDP. Designed for MCP/toolcall usage — every method returns data directly, no event subscription needed. Access it through `webView.debug` or `page.debug`.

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

| Method | Description |
|--------|-------------|
| `enable()` | Start tracking console errors, JS exceptions, network requests, navigations, and dialogs. JS dialogs are intercepted (no native dialog shown) — handle via `respondDialog()`. Also activates render crash auto-recovery. Idempotent. |
| `disable()` | Stop tracking, release CDP resources, auto-dismiss any pending dialog. |
| `isEnabled` | Whether debug mode is currently active. |
| `inspect()` | **Core query**: what happened since the last `inspect()` call? Returns navigation status, active dialog, errors, and XHR/Fetch requests. Acts as an implicit checkpoint. |
| `respondDialog(accept, promptText?)` | Respond to the active JS dialog (alert/confirm/prompt). Returns `true` if a dialog was present and handled. |
| `snapshot()` | Point-in-time health snapshot: JS heap, DOM nodes, error counts, crash status. For periodic monitoring (not post-action queries — use `inspect()` for that). |
| `getResponseBody(requestId)` | Fetch a network response body by `requestId` (from `PageInspection.requests`). CDP caches bodies with eviction — call soon after request completes. |

### PageInspection

Result of `inspect()` — answers "what happened since last check?":

```kotlin
data class PageInspection(
    val currentUrl: String,
    val navigated: Boolean,           // did URL change?
    val activeDialog: DialogInfo?,    // is a dialog blocking?
    val errors: List<PageError>,      // console errors + JS exceptions + failed requests + crashes
    val requests: List<RequestSummary>  // XHR/Fetch requests only (no fonts/images/css noise)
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
    val requestId: String,  // for getResponseBody()
    val method: String,
    val url: String,
    val status: Int?,
    val failed: Boolean = false
)
```

### Usage Example

```kotlin
webView.debug.enable()

// AI automation loop
page.click(refid)
val insp = webView.debug.inspect()

// 1. Dialog blocking?
if (insp.activeDialog != null) {
    println("Dialog: ${insp.activeDialog!!.type} ${insp.activeDialog!!.message}")
    webView.debug.respondDialog(accept = true)
}

// 2. Page navigated?
if (insp.navigated) {
    println("Navigated to: ${insp.currentUrl}")
    val snap = page.snapshot()  // re-read DOM
}

// 3. Errors?
insp.errors.forEach { println("[${it.type}] ${it.message}") }

// 4. Inspect API calls
insp.requests.forEach { println("${it.method} ${it.status} ${it.url}") }

// 5. Get response body
val body = webView.debug.getResponseBody(insp.requests.first().requestId)

webView.debug.disable()
```

### Platform Support

| Platform | Implementation |
|----------|---------------|
| JVM | Full CDP via `CefDevToolsClient` (in-process, no remote debugging port needed) |
| Android/iOS | `KBDebugNoop` — `inspect()` returns empty, `respondDialog()` returns false, all other methods return null/empty |

### Setup Timing

`enable()` starts a background daemon thread that waits up to 15s for native browser creation, then attaches CDP listeners. Allow ~1-2s after `enable()` before expecting `inspect()` to return data.
