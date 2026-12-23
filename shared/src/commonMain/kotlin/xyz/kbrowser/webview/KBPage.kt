package xyz.kbrowser.webview

import xyz.kbrowser.currentTimeMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlin.coroutines.resume
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlinx.coroutines.delay
import kotlin.random.Random
import androidx.compose.ui.graphics.Color
import xyz.kbrowser.webview.debug.KBDebug
import kotlinx.serialization.json.*

class KBPage(val webView: KBWebView) {
    val uuid: String = Random.nextLong().toString()
    val debug: KBDebug get() = webView.debug

    /** Actual render mode (JVM only; false on other platforms and fallback views). */
    val isOSR: Boolean get() = isOSRNative(webView)

    /**
     * Page background color. Defaults to black.
     *
     * External usage is identical regardless of rendering mode; internally the JVM
     * implementation branches by mode:
     * - OSR: painted by the OSR component's AWT background behind CEF's transparent raster.
     * - Non-OSR: applied inside the page via CSS injection (re-applied on every main-frame
     *   load); the native window's pre-document fallback color is fixed at engine init.
     *
     * Android/iOS: no-op property; the background is determined by the WebView's own CSS.
     */
    var backgroundColor: Color
        get() = webView.backgroundColor
        set(value) {
            webView.backgroundColor = value
        }

    /**
     * Cache of node coordinates, refreshed on [getRawAxTree].
     *
     * @Volatile keeps reads immediately visible to all threads without locking, so read-only
     * operations such as click never block while getRawAxTree holds the write lock.
     * Writes are serialized by nodeCacheWriteLock to prevent data races.
     */
    private val nodeCacheWriteLock = Mutex()
    @Volatile private var nodeCache: Map<String, AxNode> = emptyMap()

    suspend fun loadUrl(url: String) {
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val client = object : KBWebViewClient {
                    override fun onPageStarted(url: String) {}
                    override fun onPageFinished(url: String) {
                        webView.setWebViewClient(null)
                        if (continuation.isActive) continuation.resume(Unit)
                    }
                    override fun onReceivedError(error: Diagnostics) {
                        webView.setWebViewClient(null)
                        if (continuation.isActive) {
                            continuation.resumeWith(Result.failure(Exception("Failed to load page: ${error.description} (Code: ${error.errorCode})")))
                        }
                    }
                }
                
                continuation.invokeOnCancellation {
                    webView.setWebViewClient(null)
                    webView.stopLoading()
                }
                
                webView.setWebViewClient(client)
                webView.loadUrl(url)
            }
        }
    }

    /**
     * Reloads the current page and suspends until it has finished loading.
     *
     * @throws Exception when the reload fails
     */
    suspend fun reload() {
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val client = object : KBWebViewClient {
                    override fun onPageStarted(url: String) {}
                    override fun onPageFinished(url: String) {
                        webView.setWebViewClient(null)
                        if (continuation.isActive) continuation.resume(Unit)
                    }
                    override fun onReceivedError(error: Diagnostics) {
                        webView.setWebViewClient(null)
                        if (continuation.isActive) {
                            continuation.resumeWith(Result.failure(Exception("Reload failed: ${error.description} (Code: ${error.errorCode})")))
                        }
                    }
                }

                continuation.invokeOnCancellation { webView.setWebViewClient(null) }
                webView.setWebViewClient(client)
                webView.reload()
            }
        }
    }

    /**
     * Scrolls the element with [refid] into the viewport (centered vertically),
     * using the DOM scrollIntoView API.
     *
     * Requires a prior [snapshot] to populate the node cache. Returns an
     * [OperationResult] whose detail carries the post-scroll bounding rect
     * (CSS viewport pixels), so the caller can verify visibility without a
     * new snapshot.
     *
     * @throws ElementNotFoundException if [refid] is not in the cache
     */
    suspend fun scrollIntoView(refid: String): OperationResult {
        val node = nodeCache[refid] ?: throw ElementNotFoundException(refid)
        val point = runOnNode(node, """
            this.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' });
            const r = this.getBoundingClientRect();
            const win = this.ownerDocument.defaultView;
            if (r.width <= 0 || r.height <= 0 || r.right <= 0 || r.bottom <= 0 ||
                r.left >= win.innerWidth || r.top >= win.innerHeight) {
                return { reason: 'target is outside the viewport' };
            }
            return { x: r.x, y: r.y, width: r.width, height: r.height };
        """.trimIndent())
        val reason = point["reason"]?.jsonPrimitive?.contentOrNull
        return if (reason == null) OperationResult.Success("scroll_into_view", detail = point.toString())
        else OperationResult.Failure("scroll_into_view", reason)
    }

    /**
     * Waits for a condition, suspend-style. Throws [IllegalStateException] on timeout.
     *
     * - [text]       : wait until page body contains this text
     * - [textGone]   : wait until page body no longer contains this text
     * - [urlPattern] : wait until current URL contains this fragment
     *
     * At least one condition must be provided; conditions are AND-combined.
     * [selector] can require its element to be visible, hidden, attached, or detached.
     * [timeoutMs] is capped at 60s.
     */
    suspend fun waitFor(
        text: String? = null,
        textGone: String? = null,
        urlPattern: String? = null,
        timeoutMs: Long = 10_000,
        selector: String? = null,
        state: String = "visible"
    ) {
        require(text != null || textGone != null || urlPattern != null || selector != null) {
            "waitFor: provide text, textGone, urlPattern or selector"
        }
        require(state in setOf("attached", "detached", "visible", "hidden")) { "Unknown wait state: $state" }
        val conditions = buildJsonObject {
            put("text", text)
            put("textGone", textGone)
            put("selector", selector)
            put("state", state)
        }
        val timeout = timeoutMs.coerceIn(100, 60_000)
        val complete = kotlinx.coroutines.withTimeoutOrNull(timeout) {
            while (true) {
                val raw = evaluateJavascript("""
                    (() => {
                        const c = $conditions;
                        const text = document.body?.innerText ?? '';
                        if ((c.text !== null && !text.includes(c.text)) ||
                            (c.textGone !== null && text.includes(c.textGone))) return 'false';
                        if (c.selector === null) return 'true';
                        let node;
                        try { node = document.querySelector(c.selector); }
                        catch (_) { return 'invalid selector'; }
                        if (c.state === 'attached') return String(!!node);
                        if (c.state === 'detached') return String(!node);
                        const visible = !!node && node.getClientRects().length > 0 &&
                            !['hidden', 'collapse'].includes(getComputedStyle(node).visibility);
                        return String(c.state === 'visible' ? visible : !visible);
                    })()
                """.trimIndent()).trim()
                require(raw != "invalid selector") { "Invalid selector: $selector" }
                val urlOk = urlPattern == null || (webView.currentUrl.value ?: "").contains(urlPattern)
                if (raw == "true" && urlOk) return@withTimeoutOrNull
                delay(100)
            }
        }
        check(complete != null) { "waitFor timed out after ${timeout}ms" }
    }

    /**
     * Goes back in history and suspends until the previous page has finished loading.
     *
     * @throws IllegalStateException when there is no previous page in history,
     *         or the page did not finish loading within [timeoutMs]
     */
    suspend fun goBack(timeoutMs: Long = 15_000) {
        if (webView.canGoBack.value != true) throw IllegalStateException("no previous page in history")
        val timeout = timeoutMs.coerceIn(1000, 60_000)
        val deadline = currentTimeMillis() + timeout
        val urlBefore = webView.currentUrl.value
        var sawActivity = false
        withContext(Dispatchers.Main) { webView.goBack() }
        while (currentTimeMillis() < deadline) {
            val state = webView.loadingState.value
            if (state is LoadingState.Loading) sawActivity = true
            if (webView.currentUrl.value != urlBefore) sawActivity = true
            if (sawActivity && state is LoadingState.Finished) return
            delay(200)
        }
        throw IllegalStateException("goBack: page did not finish loading within ${timeout}ms")
    }

    suspend fun evaluateJavascript(script: String): String {
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                webView.evaluateJavascript(script) { result ->
                    if (continuation.isActive) {
                        continuation.resume(result)
                    }
                }
            }
        }
    }

    /**
     * Reads the current rendered page as Markdown or plain text for an AI agent.
     * A CSS [selector] can target a specific section. Otherwise, reading prefers the main content.
     * The result includes the current URL, title, and whether [maxCharacters] was reached.
     */
    suspend fun readPage(
        format: PageReadFormat = PageReadFormat.MARKDOWN,
        selector: String? = null,
        maxCharacters: Int = 80_000
    ): PageReadResult {
        require(selector == null || selector.isNotBlank()) { "selector must not be blank" }
        require(maxCharacters > 0) { "maxCharacters must be positive" }
        val result = withTimeout(10_000) { evaluateJavascript(pageReadScript(format, selector, maxCharacters)) }
        val data = Json.parseToJsonElement(result).jsonObject
        data["error"]?.jsonPrimitive?.contentOrNull?.let { throw IllegalArgumentException(it) }
        return Json.decodeFromJsonElement<PageReadResult>(data)
    }

    suspend fun clearCacheAndCookies() {
        withContext(Dispatchers.Main) {
            webView.clearCacheAndCookies()
        }
    }

    /**
     * Takes a screenshot of the page and returns PNG bytes.
     * Screenshot pixels align 1:1 with CSS coordinates (already DPR-scaled). When dimensions
     * are needed, use [webView.takeScreenshot] to get a [KBScreenshot].
     */
    suspend fun screenshot(): ByteArray? =
        webView.takeScreenshot()?.imageData

    private suspend fun getRawAxTree(): AxTreeData = nodeCacheWriteLock.withLock {
        // Prefer the native CDP route on JVM: no JS injection, not blocked by CSP.
        val nativeTree = fetchAxTreeNative(webView)
        val treeData = if (nativeTree != null) {
            nativeTree
        } else {
            // Fallback: JS injection route (Android / iOS).
            val json = evaluateJavascript(JsScripts.EXTRACT_SNAPSHOT)
            val jsonParser = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
            jsonParser.decodeFromString<AxTreeData>(json)
        }
        nodeCache = treeData.nodes.associateBy { it.refid }
        treeData
    }

    private fun liveRef(node: AxNode): LiveRef? {
        if (node.backendNodeId == null) return null
        val uniqueLabel = node.text.isNotBlank() && nodeCache.values.count {
            !it.ignored && it.role == node.role && it.text == node.text
        } == 1
        return LiveRef(debug, node, uniqueLabel)
    }

    /** Reads the current DOM state of a snapshot ref. */
    suspend fun readElement(refid: String, attribute: String? = null): JsonObject {
        val node = nodeCache[refid] ?: throw ElementNotFoundException(refid)
        val body = """
            const rect = this.getBoundingClientRect();
            return {
                tag: this.localName,
                text: this.innerText ?? this.textContent ?? '',
                value: this.value ?? null,
                checked: typeof this.checked === 'boolean' ? this.checked : this.getAttribute('aria-checked'),
                disabled: this.matches(':disabled') || !!this.closest('[aria-disabled="true"]'),
                attribute: args[0] == null ? null : this.getAttribute(args[0]),
                rect: { x: rect.x, y: rect.y, width: rect.width, height: rect.height }
            };
        """.trimIndent()
        val arg = attribute?.let(::JsonPrimitive) ?: JsonNull
        return runOnNode(node, body, arg)
    }

    private suspend fun runOnNode(node: AxNode, body: String, vararg args: JsonElement): JsonObject {
        liveRef(node)?.let { return it.run(body, *args) }
        val key = JsonPrimitive(node.refid)
        val arguments = JsonArray(args.toList())
        val response = evaluateJavascript("""
            (() => {
                const node = window.__kb_element_map?.get($key);
                if (!node?.isConnected) return '';
                const args = $arguments;
                return JSON.stringify(function() { $body }.call(node));
            })()
        """.trimIndent())
        if (response.isBlank() || response == "null") throw ElementNotFoundException(node.refid)
        return Json.parseToJsonElement(response).jsonObject
    }

    internal suspend fun fillElement(refid: String, value: String): OperationResult {
        val node = nodeCache[refid] ?: throw ElementNotFoundException(refid)
        val ref = liveRef(node) ?: return locator(node.selector).fill(value)
        val result = ref.run("""
            if (!this.matches('input, textarea') || this.matches(':disabled') || this.readOnly)
                return { reason: 'target is not an editable input' };
            this.focus();
            const prototype = this.localName === 'textarea'
                ? this.ownerDocument.defaultView.HTMLTextAreaElement.prototype
                : this.ownerDocument.defaultView.HTMLInputElement.prototype;
            Object.getOwnPropertyDescriptor(prototype, 'value').set.call(this, args[0]);
            this.dispatchEvent(new Event('input', { bubbles: true }));
            this.dispatchEvent(new Event('change', { bubbles: true }));
            return this.value === args[0] ? {} : { reason: 'input did not retain the supplied value' };
        """.trimIndent(), JsonPrimitive(value))
        val reason = result["reason"]?.jsonPrimitive?.contentOrNull
        return if (reason == null) OperationResult.Success("fill", detail = "value updated")
        else OperationResult.Failure("fill", reason)
    }

    internal suspend fun selectElement(refid: String, value: String) {
        val node = nodeCache[refid] ?: throw ElementNotFoundException(refid)
        val ref = liveRef(node)
        if (ref == null) {
            locator(node.selector).selectOption(value)
            return
        }
        val result = ref.run("""
            if (!this.matches('select:not(:disabled)')) return { reason: 'target is not an enabled select' };
            const option = Array.from(this.options).find(option => option.value === args[0] || option.textContent.trim() === args[0]);
            if (!option || option.matches(':disabled')) return { reason: 'no enabled option matches that value or text' };
            this.value = option.value;
            this.dispatchEvent(new Event('input', { bubbles: true }));
            this.dispatchEvent(new Event('change', { bubbles: true }));
            return {};
        """.trimIndent(), JsonPrimitive(value))
        result["reason"]?.jsonPrimitive?.contentOrNull?.let { error(it) }
    }

    /**
     * Clicks the element with the specified [refid] using coordinate-based interaction.
     *
     * @throws ElementNotFoundException if [refid] is not found in the cache
     */
    suspend fun click(refid: String): OperationResult {
        val node = nodeCache[refid] ?: throw ElementNotFoundException(refid)
        val ref = liveRef(node)
        val point = pointerTarget(node, ref)
        point.reason()?.let { return OperationResult.Failure("click", it) }
        if (ref == null) {
            performClickByCoordinates(webView, point.coordinate("documentX").toInt(), point.coordinate("documentY").toInt(), null)
            return OperationResult.Acknowledged
        }

        val input = CdpInput(debug)
        val x = point.coordinate("x")
        val y = point.coordinate("y")
        if (input.mouse("mouseMoved", x, y)) return pointerDialog("click")
        val current = pointerTarget(node, ref, scroll = false)
        current.reason()?.let { return OperationResult.Failure("click", it) }
        if (current.coordinate("x") != x || current.coordinate("y") != y) {
            return OperationResult.Failure("click", "target moved after pointer hover; retry the click")
        }
        if (input.mouse("mousePressed", x, y) || input.mouse("mouseReleased", x, y)) return pointerDialog("click")
        return OperationResult.Success("click", detail = "checked hit target and dispatched browser input")
    }

    private suspend fun pointerTarget(
        node: AxNode, ref: LiveRef?, scroll: Boolean = true, requireEnabled: Boolean = true
    ): JsonObject {
        val point = ref?.point(scroll, requireEnabled)
            ?: runOnNode(node, pointerPoint(false), JsonPrimitive(scroll), JsonPrimitive(requireEnabled))
        if (point["detached"]?.jsonPrimitive?.booleanOrNull == true) throw ElementNotFoundException(node.refid)
        return point
    }

    private fun JsonObject.reason() = get("reason")?.jsonPrimitive?.contentOrNull
    private fun JsonObject.coordinate(key: String) = getValue(key).jsonPrimitive.double
    private fun pointerDialog(action: String) =
        OperationResult.Success(action, verified = false, detail = "JavaScript dialog opened; respond with browser_act dialog")

    /**
     * Clicks the element with the specified [refid] using JS-based interaction.
     *
     * @throws ElementNotFoundException if [refid] is not found in the cache
     */
    suspend fun jsClick(refid: String) {
        val node = nodeCache[refid] ?: throw ElementNotFoundException(refid)
        val ref = liveRef(node)
        if (ref == null) performClickByJs(webView, node.selector)
        else ref.run("this.click(); return {};")
    }

    /**
     * Hovers over the element with the specified [refid] using coordinate-based interaction.
     *
     * @throws ElementNotFoundException if [refid] is not found in the cache
     */
    suspend fun hover(refid: String) {
        val node = nodeCache[refid] ?: throw ElementNotFoundException(refid)
        val ref = liveRef(node)
        val point = pointerTarget(node, ref, requireEnabled = false)
        point.reason()?.let { error(it) }
        if (ref != null) CdpInput(debug).mouse("mouseMoved", point.coordinate("x"), point.coordinate("y"))
        else performHoverByCoordinates(webView, point.coordinate("documentX").toInt(), point.coordinate("documentY").toInt(), null)
    }

    /**
     * Hovers over the element with the specified [refid] using JS-based interaction.
     *
     * @throws ElementNotFoundException if [refid] is not found in the cache
     */
    suspend fun jsHover(refid: String) {
        val node = nodeCache[refid] ?: throw ElementNotFoundException(refid)
        performHoverByJs(webView, node.selector)
    }

    /**
     * Scrolls the element with the specified [refid] using coordinate-based interaction.
     *
     * @throws ElementNotFoundException if [refid] is not found in the cache
     */
    suspend fun scroll(refid: String, deltaX: Int, deltaY: Int): OperationResult {
        val node = nodeCache[refid] ?: throw ElementNotFoundException(refid)
        val result = runOnNode(node, SCROLL_BY, JsonPrimitive(deltaX), JsonPrimitive(deltaY))
        return scrollResult(result)
    }

    /** Scrolls the main document without scrolling any nested container. */
    suspend fun scrollPage(deltaX: Int, deltaY: Int): OperationResult {
        val result = evaluateJavascript("""
            (() => {
                const args = [$deltaX, $deltaY];
                return JSON.stringify(function() { $SCROLL_BY }.call(document.scrollingElement));
            })()
        """.trimIndent())
        return scrollResult(Json.parseToJsonElement(result).jsonObject)
    }

    private fun scrollResult(result: JsonObject): OperationResult {
        val dx = result.getValue("dx").jsonPrimitive.double
        val dy = result.getValue("dy").jsonPrimitive.double
        val status = if (dx == 0.0 && dy == 0.0) "unchanged" else "scrolled"
        return OperationResult.Success("scroll", detail = "$status dx=$dx dy=$dy")
    }

    /**
     * Scrolls the element with the specified [refid] using JS-based interaction.
     *
     * @throws ElementNotFoundException if [refid] is not found in the cache
     */
    suspend fun jsScroll(refid: String, deltaX: Int, deltaY: Int) {
        val node = nodeCache[refid] ?: throw ElementNotFoundException(refid)
        performScrollByJs(webView, node.selector, deltaX, deltaY)
    }

    /**
     * Drags from start element to end element using coordinate-based interaction.
     *
     * @throws ElementNotFoundException if start or end refid is not found in the cache
     */
    suspend fun drag(startRefid: String, endRefid: String): OperationResult {
        val startNode = nodeCache[startRefid] ?: throw ElementNotFoundException(startRefid)
        val endNode = nodeCache[endRefid] ?: throw ElementNotFoundException(endRefid)
        val startRef = liveRef(startNode)
        val endRef = liveRef(endNode)
        val origin = pointerTarget(startNode, startRef)
        origin.reason()?.let { return OperationResult.Failure("drag", it) }
        val target = pointerTarget(endNode, endRef, scroll = false)
        target.reason()?.let { return OperationResult.Failure("drag", it) }
        if (startRef == null || endRef == null) {
            dragByCoordinates(
                origin.coordinate("documentX").toInt(), origin.coordinate("documentY").toInt(),
                target.coordinate("documentX").toInt(), target.coordinate("documentY").toInt()
            )
            return OperationResult.Acknowledged
        }

        val input = CdpInput(debug)
        val x = origin.coordinate("x")
        val y = origin.coordinate("y")
        val endX = target.coordinate("x")
        val endY = target.coordinate("y")
        if (input.mouse("mouseMoved", x, y)) return pointerDialog("drag")
        val current = pointerTarget(startNode, startRef, scroll = false)
        current.reason()?.let { return OperationResult.Failure("drag", it) }
        if (current.coordinate("x") != x || current.coordinate("y") != y) {
            return OperationResult.Failure("drag", "source moved after pointer hover; retry the drag")
        }
        if (input.mouse("mousePressed", x, y)) return pointerDialog("drag")
        var currentX = x
        var currentY = y
        var dialogOpened = false
        try {
            for (step in 1..12) {
                currentX = x + (endX - x) * step / 12
                currentY = y + (endY - y) * step / 12
                dialogOpened = input.mouse("mouseMoved", currentX, currentY, dragging = true)
                if (dialogOpened) break
                delay(15)
            }
        } finally {
            if (!dialogOpened) {
                dialogOpened = withContext(kotlinx.coroutines.NonCancellable) {
                    input.mouse("mouseReleased", currentX, currentY)
                }
            }
        }
        return if (dialogOpened) pointerDialog("drag") else OperationResult.Acknowledged
    }

    /**
     * Drags from start element to end element using JS-based interaction.
     *
     * @throws ElementNotFoundException if start or end refid is not found in the cache
     */
    suspend fun jsDrag(startRefid: String, endRefid: String) {
        val startNode = nodeCache[startRefid] ?: throw ElementNotFoundException(startRefid)
        val endNode = nodeCache[endRefid] ?: throw ElementNotFoundException(endRefid)
        performDragByJs(webView, startNode.selector, endNode.selector)
    }

    suspend fun clickByCoordinates(x: Int, y: Int): OperationResult {
        performClickByCoordinates(webView, x, y, null)
        return OperationResult.Acknowledged
    }

    suspend fun hoverByCoordinates(x: Int, y: Int) {
        performHoverByCoordinates(webView, x, y, null)
    }

    suspend fun scrollByCoordinates(x: Int, y: Int, deltaX: Int, deltaY: Int): OperationResult {
        performScrollByCoordinates(webView, x, y, deltaX, deltaY)
        return OperationResult.Acknowledged
    }

    suspend fun dragByCoordinates(startX: Int, startY: Int, endX: Int, endY: Int) {
        performDragByCoordinates(webView, startX, startY, endX, endY)
    }

    private suspend fun focusElement(refid: String) {
        val node = nodeCache[refid] ?: throw ElementNotFoundException(refid)
        val result = runOnNode(node, """
            if (this.matches(':disabled')) return { focused: false };
            this.focus();
            let active = this.ownerDocument.activeElement;
            while (active?.shadowRoot?.activeElement) active = active.shadowRoot.activeElement;
            return { focused: active === this || this.contains(active) };
        """.trimIndent())
        check(result["focused"]?.jsonPrimitive?.booleanOrNull == true) { "Could not focus $refid" }
    }

    internal suspend fun typeElement(refid: String, text: String, delayMs: Int) {
        require(delayMs >= 0) { "delayMs must be nonnegative" }
        focusElement(refid)
        CdpInput(debug).type(text, delayMs)
    }

    internal suspend fun pressInput(chord: String, refid: String?) {
        if (refid != null) focusElement(refid)
        CdpInput(debug).press(chord)
    }

    suspend fun press(key: KeyboardKey) {
        performKeyPress(webView, key)
    }

    suspend fun pressKeyCombination(modifier: KeyboardKey, key: KeyboardKey) {
        performKeyCombination(webView, modifier, key)
    }

    suspend fun typeChar(char: Char) {
        performTypeChar(webView, char)
    }

    suspend fun type(text: String) {
        for (char in text) typeChar(char)
    }

    /**
     * Creates a [KBLocator] for the given selector.
     * Supports "css=" and "xpath=" prefixes. Defaults to CSS.
     */
    fun locator(selector: String): KBLocator {
        return if (selector.startsWith("xpath=")) {
            KBLocator(this, selector.removePrefix("xpath="), KBSelectorType.XPATH)
        } else {
            KBLocator(this, selector.removePrefix("css="), KBSelectorType.CSS)
        }
    }

    fun getByRole(role: String, name: String? = null): KBLocator {
        return KBLocator(this, role, KBSelectorType.ROLE, name = name)
    }

    fun getByText(text: String, exact: Boolean = true): KBLocator {
        return KBLocator(this, text, KBSelectorType.TEXT, exact = exact)
    }

    fun getByLabel(label: String): KBLocator {
        return KBLocator(this, label, KBSelectorType.LABEL)
    }

    fun getByPlaceholder(text: String): KBLocator {
        return KBLocator(this, text, KBSelectorType.PLACEHOLDER)
    }

    fun getByAltText(text: String): KBLocator {
        return KBLocator(this, text, KBSelectorType.ALT_TEXT)
    }

    fun getByTitle(title: String): KBLocator {
        return KBLocator(this, title, KBSelectorType.TITLE)
    }

    fun getByTestId(testId: String): KBLocator {
        return KBLocator(this, testId, KBSelectorType.TEST_ID)
    }

    /**
     * Starts or ends desktop automation ownership for this page. While active, the
     * page suppresses native JavaScript `alert()` calls. Desktop OSR also shows the
     * automation overlay and blocks user input. Use the desktop callback overload
     * to stop or pause automation before handing control back.
     */
    fun setInteractionLocked(locked: Boolean) {
        setInteractionLockedNative(webView, locked)
    }

    /**
     * Updates the mouse trail position (shows the automation cursor animation while interaction
     * is locked).
     * Coordinates are viewport coordinates (CSS pixels). JVM only.
     */
    fun updateMouseTrail(viewportX: Int, viewportY: Int) {
        updateMouseTrailNative(webView, viewportX, viewportY)
    }

    /**
     * Returns the current page state as a [SnapshotResult].
     *
     * [mode] controls the scope of both output formats.
     * [SnapshotMode.VIEWPORT] limits the view to the viewport and its semantic context.
     * [SnapshotMode.CLEAN] includes cleaned nodes outside the viewport.
     *
     * [SnapshotResult.text], [SnapshotResult.yaml], and [SnapshotResult.rawTree] use the
     * same capture and ref IDs.
     */
    suspend fun snapshot(mode: SnapshotMode = SnapshotMode.VIEWPORT): SnapshotResult =
        snapshot(mode, SnapshotOptions())

    suspend fun snapshot(mode: SnapshotMode, options: SnapshotOptions): SnapshotResult {
        val rawTree = getRawAxTree()
        val scope = options.selector?.let { selector ->
            val documentNode = rawTree.nodes.firstOrNull { it.documentBackendNodeId != null && it.documentLoaderId != null }
                ?: error("Selector-scoped snapshots require the native CDP tree")
            snapshotScope(debug, requireNotNull(documentNode.documentBackendNodeId), requireNotNull(documentNode.documentLoaderId), selector)
        }
        return rawTree.renderSnapshot(mode, options, scope)
    }

    /**
     * Callback for new tab/window requests.
     * Fired when a page requests a new window via target="_blank", window.open(), etc.
     * Delegates directly to [KBWebView.onNewWindowRequest].
     *
     * Example:
     * ```kotlin
     * page.onNewPage = { url -> println("Opening new page: $url") }
     * ```
     */
    var onNewPage: ((url: String) -> Unit)?
        get() = webView.onNewWindowRequest
        set(value) { webView.onNewWindowRequest = value }

    /**
     * Callback for file dialog requests.
     * Delegates directly to [KBWebView.onFileDialogRequest].
     *
     * JVM Desktop: when set, file selection is handled by the caller; when unset, the request
     * is silently cancelled.
     * Android/iOS: no-op; file uploads go through the platform's native flow.
     */
    var onFileDialog: ((request: KBFileDialogRequest, callback: KBFileDialogCallback) -> Unit)?
        get() = webView.onFileDialogRequest
        set(value) { webView.onFileDialogRequest = value }

    /**
     * Uploads files in one step.
     *
     * For `<input type="file">` elements: [refid] points at the input element itself
     * (the upload works even when the element is hidden).
     *
     * JVM Desktop: sets files on the input element directly via CDP DOM.setFileInputFiles —
     * no file dialog, no user gesture, no visibility requirement.
     *
     * Android/iOS: not supported (mobile uses the platform's native file dialog); throws
     * UnsupportedOperationException.
     *
     * @param refid refid of the input[type=file] element
     * @param filePaths absolute paths of the files to upload
     * @throws ElementNotFoundException if [refid] is not in the cache
     * @throws UnsupportedOperationException on Android/iOS
     */
    suspend fun uploadFile(refid: String, filePaths: List<String>) {
        val node = nodeCache[refid] ?: throw ElementNotFoundException(refid)
        val ref = liveRef(node)
        if (ref == null) performSetFiles(webView, node.selector, filePaths)
        else ref.upload(filePaths)
    }

    /**
     * Uploads files in one step (CSS selector variant).
     *
     * Locates the input[type=file] element directly by CSS selector, without relying on the
     * AX tree cache. Useful for hidden (display:none) inputs that never appear in the AX tree.
     *
     * JVM Desktop: sets files directly via CDP DOM.setFileInputFiles.
     * Android/iOS: not supported; throws UnsupportedOperationException.
     *
     * @param selector CSS selector, e.g. "#fileInput" or "input[type=file]"
     * @param filePaths absolute paths of the files to upload
     */
    suspend fun uploadFileBySelector(selector: String, filePaths: List<String>) {
        performSetFiles(webView, selector, filePaths)
    }

    fun close() {
        webView.destroy()
    }

}

private val SCROLL_BY = """
    const beforeX = this.scrollLeft;
    const beforeY = this.scrollTop;
    this.scrollBy({ left: args[0], top: args[1], behavior: 'instant' });
    return { dx: this.scrollLeft - beforeX, dy: this.scrollTop - beforeY };
""".trimIndent()
