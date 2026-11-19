package xyz.kbrowser.webview.debug

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.cef.CefApp
import org.cef.browser.CefBrowser
import org.cef.handler.CefRequestHandler
import org.cef.handler.CefRequestHandlerAdapter
import xyz.kbrowser.jcef.KBCefClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class KBDebugJvm(
    private val cefBrowser: CefBrowser,
    private val cefClient: KBCefClient,
    private val pointerFeedback: (String) -> Unit,
    private val isAutomationActive: () -> Boolean,
    private val awaitAlertPolicy: suspend () -> Unit
) : KBDebug, CdpTransport, DialogAwarePointer {

    private val enabledFlag = AtomicBoolean(false)
    @Volatile private var devTools: org.cef.browser.CefDevToolsClient? = null
    @Volatile private var crashedRecently = false

    @Volatile private var lastInspectMs: Long = 0L
    @Volatile private var lastKnownUrl: String = ""
    private val dialogs = MutableStateFlow<DialogInfo?>(null)
    private var pendingDialog: DialogInfo?
        get() = dialogs.value
        set(value) { dialogs.value = value }
    @Volatile private var pendingPointerRelease: String? = null
    private val nativeResponse = MutableStateFlow<((Boolean, String) -> Unit)?>(null)
    @Volatile private var hasNativeDialogHandler = false
    private val usesRemoteMacDialogs =
        System.getProperty("os.name").startsWith("Mac", ignoreCase = true) && CefApp.isRemoteEnabled()

    private val _events = MutableSharedFlow<DebugEvent>(
        replay = 500,
        extraBufferCapacity = 0,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )

    private data class NetBuilder(
        val requestId: String,
        val url: String,
        val method: String,
        var status: Int? = null,
        var mimeType: String? = null,
        var resourceType: String? = null,
        var encodedDataLength: Long? = null,
        var failed: Boolean = false,
        var errorText: String? = null,
        val timestamp: Long
    )

    private val networkRequests = ConcurrentHashMap<String, NetBuilder>()

    private val crashHandler = object : CefRequestHandlerAdapter() {
        override fun onRenderProcessTerminated(
            browser: CefBrowser,
            status: CefRequestHandler.TerminationStatus,
            errorCode: Int,
            errorString: String?
        ) {
            crashedRecently = true
            _events.tryEmit(DebugEvent.RenderCrash(
                timestamp = System.currentTimeMillis(),
                status = status.name,
                errorCode = errorCode,
                errorString = errorString
            ))
            javax.swing.SwingUtilities.invokeLater { browser.reload() }
        }
    }

    override val isEnabled: Boolean get() = enabledFlag.get()

    override fun enable() {
        if (!enabledFlag.compareAndSet(false, true)) return
        lastInspectMs = System.currentTimeMillis()
        lastKnownUrl = cefBrowser.url ?: ""
        Thread({
            try {
                xyz.kbrowser.jcef.CefNativeReadyLatch.awaitBlocking(cefBrowser, 15)
                if (!enabledFlag.get()) return@Thread
                val dt = cefBrowser.devToolsClient ?: return@Thread
                if (dt.isClosed) return@Thread
                devTools = dt

                for (domain in listOf("Runtime", "Network", "Performance", "Page")) {
                    try {
                        dt.executeDevToolsMethod("$domain.enable", "{}").get(3, TimeUnit.SECONDS)
                    } catch (_: Exception) {}
                }

                try { cefClient.addRequestHandler(crashHandler, cefBrowser) } catch (_: Exception) {}

                dt.addEventListener { method, paramsJson ->
                    if (!enabledFlag.get()) return@addEventListener
                    runCatching { handleCdpEvent(method, paramsJson) }
                }
            } catch (_: Exception) {}
        }, "KB-Debug-Setup").apply { isDaemon = true }.start()
    }

    override fun disable() {
        if (!enabledFlag.compareAndSet(true, false)) return
        val dt = devTools
        if (dt != null && !dt.isClosed) {
            for (domain in listOf("Runtime", "Network", "Performance", "Page")) {
                try { dt.executeDevToolsMethod("$domain.disable", "{}") } catch (_: Exception) {}
            }
            try { dt.executeDevToolsMethod("Page.handleJavaScriptDialog", """{"accept":false}""") } catch (_: Exception) {}
        }
        try { cefClient.removeRequestHandler(crashHandler, cefBrowser) } catch (_: Exception) {}
        networkRequests.clear()
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        _events.resetReplayCache()
        crashedRecently = false
        devTools = null
        pendingDialog = null
        pendingPointerRelease = null
        nativeResponse.value = null
        lastInspectMs = 0L
    }

    override suspend fun inspect(): PageInspection {
        val now = System.currentTimeMillis()
        val sinceMs = lastInspectMs
        val cache = _events.replayCache

        val recentEvents = cache.filter { it.timestamp > sinceMs }

        val currentUrl = cefBrowser.url ?: ""
        val navigated = lastKnownUrl.isNotEmpty() && currentUrl != lastKnownUrl

        val errors = mutableListOf<PageError>()
        recentEvents.filter { it is DebugEvent.ConsoleLog && it.level == ConsoleLevel.ERROR }
            .forEach { e -> e as DebugEvent.ConsoleLog; errors.add(PageError("console_error", e.text)) }
        recentEvents.filterIsInstance<DebugEvent.JsException>()
            .forEach { errors.add(PageError("js_exception", it.message)) }
        recentEvents.filterIsInstance<DebugEvent.NetworkRequest>().filter { it.failed }
            .forEach { errors.add(PageError("network_failed", "${it.method} ${it.url} ${it.errorText ?: ""}")) }
        recentEvents.filterIsInstance<DebugEvent.RenderCrash>()
            .forEach { errors.add(PageError("render_crash", "${it.status}: ${it.errorString ?: ""}")) }

        val requests = recentEvents.filterIsInstance<DebugEvent.NetworkRequest>()
            .filter { isXhrLike(it.resourceType, it.url) }
            .map { RequestSummary(it.requestId, it.method, it.url, it.status, it.failed) }

        val inspection = PageInspection(
            currentUrl = currentUrl,
            navigated = navigated,
            activeDialog = pendingDialog,
            errors = errors,
            requests = requests
        )

        lastInspectMs = now
        lastKnownUrl = currentUrl
        return inspection
    }

    internal fun captureNativeDialog(
        type: DialogType,
        message: String,
        defaultPrompt: String?,
        origin: String,
        respond: (Boolean, String) -> Unit
    ) {
        nativeResponse.value = respond
        val dialog = DialogInfo(type, message, defaultPrompt)
        if (dialogs.compareAndSet(null, dialog)) {
            _events.tryEmit(DebugEvent.Dialog(System.currentTimeMillis(), type, message, origin, defaultPrompt))
        }
    }

    override suspend fun respondDialog(accept: Boolean, promptText: String?): Boolean {
        val dialog = pendingDialog ?: return false
        val dt = devTools?.takeUnless { it.isClosed } ?: cefBrowser.devToolsClient ?: return false
        val native = nativeResponse.value ?: if (hasNativeDialogHandler) {
            withTimeoutOrNull(1_000) { nativeResponse.first { it != null } }
        } else null
        if (native == null && hasNativeDialogHandler && usesRemoteMacDialogs) {
            // A CDP dialog event can arrive without a CefJSDialogCallback in
            // macOS Remote CEF. A response to the native dialog needs its callback.
            error("Automatic response is unavailable for a native dialog in macOS remote JCEF")
        }
        return try {
            if (native != null) {
                nativeResponse.compareAndSet(native, null)
                withContext(Dispatchers.IO) { native(accept, promptText.orEmpty()) }
            } else {
                val params = buildJsonObject {
                    put("accept", accept)
                    if (promptText != null) put("promptText", promptText)
                }
                val response = executeCdp("Page.handleJavaScriptDialog", params.toString()) ?: return false
                if (response.contains("\"error\"")) return false
            }

            dialogs.compareAndSet(dialog, null)
            pendingPointerRelease?.let { release ->
                pendingPointerRelease = null
                if (pendingDialog == null && !dt.isClosed) dispatchPointer(release, null)
            }
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun snapshot(): DebugSnapshot {
        val dt = devTools
        val metrics = if (dt != null && !dt.isClosed) fetchMetrics(dt) else null
        val cache = _events.replayCache

        val consoleErrors = cache.count { it is DebugEvent.ConsoleLog && it.level == ConsoleLevel.ERROR }
        val jsExceptions = cache.count { it is DebugEvent.JsException }
        val failedReqs = cache.count { it is DebugEvent.NetworkRequest && it.failed }
        val totalReqs = cache.count { it is DebugEvent.NetworkRequest }

        val recentErrors = cache.filter { e ->
            (e is DebugEvent.ConsoleLog && e.level == ConsoleLevel.ERROR) ||
            e is DebugEvent.JsException ||
            (e is DebugEvent.NetworkRequest && e.failed) ||
            e is DebugEvent.RenderCrash
        }.takeLast(20)

        return DebugSnapshot(
            jsHeapUsedSize = metrics?.get("JSHeapUsedSize") ?: 0L,
            jsHeapTotalSize = metrics?.get("JSHeapTotalSize") ?: 0L,
            domNodeCount = (metrics?.get("Nodes") ?: 0L).toInt(),
            jsEventListeners = (metrics?.get("JSEventListeners") ?: 0L).toInt(),
            documents = (metrics?.get("Documents") ?: 0L).toInt(),
            consoleErrorCount = consoleErrors,
            jsExceptionCount = jsExceptions,
            failedRequestCount = failedReqs,
            totalRequestCount = totalReqs,
            crashedRecently = crashedRecently,
            recentErrors = recentErrors
        )
    }

    private suspend fun fetchMetrics(
        dt: org.cef.browser.CefDevToolsClient
    ): Map<String, Long>? {
        return withContext(Dispatchers.IO) {
            try {
                val json = dt.executeDevToolsMethod("Performance.getMetrics", "{}")
                    .get(5, TimeUnit.SECONDS) ?: return@withContext null
                val root = Json.parseToJsonElement(json).jsonObject
                val arr = (root["result"]?.jsonObject?.get("metrics") ?: root["metrics"])
                    ?.jsonArray ?: return@withContext null
                arr.associate {
                    val m = it.jsonObject
                    val name: String = m["name"]?.jsonPrimitive?.content ?: ""
                    val value: Long = m["value"]?.jsonPrimitive?.content?.toDoubleOrNull()?.toLong() ?: 0L
                    name to value
                }.filterKeys { it.isNotEmpty() }
            } catch (_: Exception) {
                null
            }
        }
    }

    override suspend fun getResponseBody(requestId: String): String? {
        val dt = devTools ?: return null
        if (dt.isClosed) return null
        return withContext(Dispatchers.IO) {
            try {
                val escaped = Json.encodeToString(JsonPrimitive(requestId))
                val result = dt.executeDevToolsMethod(
                    "Network.getResponseBody", """{"requestId":$escaped}"""
                ).get(5, TimeUnit.SECONDS) ?: return@withContext null
                val root = Json.parseToJsonElement(result).jsonObject
                (root["result"]?.jsonObject?.get("body") ?: root["body"])
                    ?.jsonPrimitive?.content
            } catch (_: Exception) {
                null
            }
        }
    }

    @JvmSynthetic
    override suspend fun executeCdp(method: String, params: String): String? {
        awaitAlertPolicy()
        val dt = devTools?.takeUnless { it.isClosed } ?: cefBrowser.devToolsClient ?: return null
        if (dt.isClosed) return null
        return withContext(Dispatchers.IO) {
            try {
                dt.executeDevToolsMethod(method, params).get(15, TimeUnit.SECONDS)
            } catch (_: Exception) {
                null
            }
        }
    }

    override suspend fun dispatchPointer(params: String, releaseAfterDialog: String?): Boolean = coroutineScope {
        awaitAlertPolicy()
        val dt = devTools?.takeUnless { it.isClosed } ?: cefBrowser.devToolsClient
            ?: error("DevTools client is unavailable")
        check(pendingDialog == null) { "Respond to the active JavaScript dialog before sending pointer input" }
        val opened = async(start = CoroutineStart.UNDISPATCHED) { dialogs.first { it != null } }
        val sent = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) {
                suspendCancellableCoroutine<String?> { continuation ->
                    dt.executeDevToolsMethod("Input.dispatchMouseEvent", params).whenComplete { value, error ->
                        if (error != null) continuation.resumeWithException(error)
                        else continuation.resume(value)
                    }
                }
            }
        }
        try {
            select {
                opened.onAwait {
                    pendingPointerRelease = releaseAfterDialog
                    true
                }
                sent.onAwait { result ->
                    if (pendingDialog != null) {
                        pendingPointerRelease = releaseAfterDialog
                        true
                    } else {
                        check(result != null && !result.contains("\"error\"")) { "Browser rejected pointer input" }
                        false
                    }
                }
            }
        } finally {
            opened.cancel()
            sent.cancel()
        }
    }.also { pointerFeedback(params) }

    private fun handleCdpEvent(method: String, paramsJson: String) {
        when (method) {
            "Runtime.consoleAPICalled" -> handleConsoleApi(paramsJson)
            "Runtime.exceptionThrown" -> handleException(paramsJson)
            "Network.requestWillBeSent" -> handleNetRequest(paramsJson)
            "Network.responseReceived" -> handleNetResponse(paramsJson)
            "Network.loadingFinished" -> handleNetFinished(paramsJson)
            "Network.loadingFailed" -> handleNetFailed(paramsJson)
            "Page.frameNavigated" -> handleNavigation(paramsJson)
            "Page.javascriptDialogOpening" -> handleDialogOpening(paramsJson)
            "Page.javascriptDialogClosed" -> handleDialogClosed(paramsJson)
        }
    }

    private fun handleConsoleApi(paramsJson: String) {
        val p = Json.parseToJsonElement(paramsJson).jsonObject
        val type = p["type"]?.jsonPrimitive?.content ?: "log"
        val level = when (type) {
            "log" -> ConsoleLevel.LOG
            "info" -> ConsoleLevel.INFO
            "warning" -> ConsoleLevel.WARNING
            "error" -> ConsoleLevel.ERROR
            "debug" -> ConsoleLevel.DEBUG
            else -> ConsoleLevel.LOG
        }
        val text = p["args"]?.jsonArray?.joinToString(" ") { arg ->
            val o = arg.jsonObject
            o["value"]?.jsonPrimitive?.content
                ?: o["description"]?.jsonPrimitive?.content
                ?: o["type"]?.jsonPrimitive?.content
                ?: ""
        } ?: ""

        val frames = p["stackTrace"]?.jsonObject?.get("callFrames")?.jsonArray
        val firstFrame = frames?.firstOrNull()?.jsonObject
        val stackTrace = frames?.joinToString("\n") { f ->
            val fo = f.jsonObject
            "    at ${fo["functionName"]?.jsonPrimitive?.content ?: "<anon>"}" +
                " (${fo["url"]?.jsonPrimitive?.content ?: ""}:${fo["lineNumber"]?.jsonPrimitive?.content ?: 0})"
        }

        _events.tryEmit(DebugEvent.ConsoleLog(
            timestamp = System.currentTimeMillis(),
            level = level,
            text = text,
            url = firstFrame?.get("url")?.jsonPrimitive?.content,
            lineNo = firstFrame?.get("lineNumber")?.jsonPrimitive?.content?.toIntOrNull(),
            columnNo = firstFrame?.get("columnNumber")?.jsonPrimitive?.content?.toIntOrNull(),
            stackTrace = stackTrace
        ))
    }

    private fun handleException(paramsJson: String) {
        val p = Json.parseToJsonElement(paramsJson).jsonObject
        val details = p["exceptionDetails"]?.jsonObject ?: return
        val exc = details["exception"]?.jsonObject
        val message = exc?.get("description")?.jsonPrimitive?.content
            ?: details["text"]?.jsonPrimitive?.content
            ?: "Unknown exception"
        val frames = details["stackTrace"]?.jsonObject?.get("callFrames")?.jsonArray
        val firstFrame = frames?.firstOrNull()?.jsonObject
        val stackTrace = frames?.joinToString("\n") { f ->
            val fo = f.jsonObject
            "    at ${fo["functionName"]?.jsonPrimitive?.content ?: "<anon>"}" +
                " (${fo["url"]?.jsonPrimitive?.content ?: ""}:${fo["lineNumber"]?.jsonPrimitive?.content ?: 0})"
        }

        _events.tryEmit(DebugEvent.JsException(
            timestamp = System.currentTimeMillis(),
            message = message,
            sourceUrl = firstFrame?.get("url")?.jsonPrimitive?.content
                ?: details["url"]?.jsonPrimitive?.content,
            lineNo = (firstFrame?.get("lineNumber")?.jsonPrimitive?.content?.toIntOrNull()
                ?: details["lineNumber"]?.jsonPrimitive?.content?.toIntOrNull()),
            columnNo = (firstFrame?.get("columnNumber")?.jsonPrimitive?.content?.toIntOrNull()
                ?: details["columnNumber"]?.jsonPrimitive?.content?.toIntOrNull()),
            stackTrace = stackTrace
        ))
    }

    private fun handleNetRequest(paramsJson: String) {
        val p = Json.parseToJsonElement(paramsJson).jsonObject
        val requestId = p["requestId"]?.jsonPrimitive?.content ?: return
        val request = p["request"]?.jsonObject ?: return
        val url = request["url"]?.jsonPrimitive?.content ?: return
        val method = request["method"]?.jsonPrimitive?.content ?: "GET"
        val type = p["type"]?.jsonPrimitive?.content
        networkRequests[requestId] = NetBuilder(
            requestId = requestId,
            url = url,
            method = method,
            resourceType = type,
            timestamp = System.currentTimeMillis()
        )
    }

    private fun handleNetResponse(paramsJson: String) {
        val p = Json.parseToJsonElement(paramsJson).jsonObject
        val requestId = p["requestId"]?.jsonPrimitive?.content ?: return
        val builder = networkRequests[requestId] ?: return
        val response = p["response"]?.jsonObject ?: return
        builder.status = response["status"]?.jsonPrimitive?.content?.toIntOrNull()
        builder.mimeType = response["mimeType"]?.jsonPrimitive?.content
        p["type"]?.jsonPrimitive?.content?.let { builder.resourceType = it }
    }

    private fun handleNetFinished(paramsJson: String) {
        val p = Json.parseToJsonElement(paramsJson).jsonObject
        val requestId = p["requestId"]?.jsonPrimitive?.content ?: return
        val builder = networkRequests.remove(requestId) ?: return
        builder.encodedDataLength = p["encodedDataLength"]?.jsonPrimitive?.content?.toLongOrNull()
        emitNetwork(builder)
    }

    private fun handleNetFailed(paramsJson: String) {
        val p = Json.parseToJsonElement(paramsJson).jsonObject
        val requestId = p["requestId"]?.jsonPrimitive?.content ?: return
        val builder = networkRequests.remove(requestId) ?: return
        builder.failed = true
        builder.errorText = p["errorText"]?.jsonPrimitive?.content
        emitNetwork(builder)
    }

    private fun emitNetwork(b: NetBuilder) {
        _events.tryEmit(DebugEvent.NetworkRequest(
            timestamp = b.timestamp,
            requestId = b.requestId,
            url = b.url,
            method = b.method,
            status = b.status,
            mimeType = b.mimeType,
            resourceType = b.resourceType,
            encodedDataLength = b.encodedDataLength,
            failed = b.failed,
            errorText = b.errorText
        ))
    }

    private fun handleNavigation(paramsJson: String) {
        val p = Json.parseToJsonElement(paramsJson).jsonObject
        val frame = p["frame"]?.jsonObject ?: return
        val url = frame["url"]?.jsonPrimitive?.content ?: return
        _events.tryEmit(DebugEvent.Navigation(
            timestamp = System.currentTimeMillis(),
            url = url
        ))
    }

    private fun handleDialogOpening(paramsJson: String) {
        val p = Json.parseToJsonElement(paramsJson).jsonObject
        val type = p["type"]?.jsonPrimitive?.content ?: "alert"
        if (type == "alert" && isAutomationActive()) return
        val dialogType = when (type) {
            "confirm" -> DialogType.CONFIRM
            "prompt" -> DialogType.PROMPT
            "beforeunload" -> DialogType.BEFOREUNLOAD
            else -> DialogType.ALERT
        }
        val message = p["message"]?.jsonPrimitive?.content ?: ""
        val url = p["url"]?.jsonPrimitive?.content
        val defaultPrompt = p["defaultPrompt"]?.jsonPrimitive?.content

        hasNativeDialogHandler = p["hasBrowserHandler"]?.jsonPrimitive?.booleanOrNull == true
        pendingDialog = DialogInfo(dialogType, message, defaultPrompt)
        _events.tryEmit(DebugEvent.Dialog(
            timestamp = System.currentTimeMillis(),
            type = dialogType,
            message = message,
            url = url,
            defaultPrompt = defaultPrompt
        ))
    }

    private fun handleDialogClosed(paramsJson: String) {
        pendingDialog = null
    }

    private fun isXhrLike(resourceType: String?, url: String): Boolean {
        if (resourceType in XHR_LIKE_TYPES) return true
        val ext = url.substringAfterLast('?', "").substringAfterLast('#', "").substringAfterLast('.', "")
        return ext.lowercase() !in STATIC_EXTENSIONS
    }

    companion object {
        private val XHR_LIKE_TYPES = setOf("XHR", "Fetch", "Document", "WebSocket", "EventSource", "Other")
        private val STATIC_EXTENSIONS = setOf(
            "css", "js", "mjs", "png", "jpg", "jpeg", "gif", "svg", "ico",
            "woff", "woff2", "ttf", "otf", "eot", "mp4", "webm", "mp3",
            "wav", "ogg", "flac", "webp", "avif", "map"
        )
    }
}
