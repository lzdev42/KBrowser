package xyz.kbrowser.webview

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.cef.CefApp
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.browser.CefRendering
import org.cef.handler.CefLoadHandler
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.misc.CefPdfPrintSettings
import xyz.kbrowser.jcef.KBCefApp
import xyz.kbrowser.jcef.KBCefOSRHandlerFactory
import xyz.kbrowser.jcef.KBCefOsrComponent
import java.nio.file.Files
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object KBPdf {
    /**
     * Prints a trusted HTML document or fragment. Requires initialized desktop KBrowser with OSR.
     * [fonts] maps CSS family names to font file bytes. Use those names in your HTML styles.
     */
    suspend fun fromHtml(
        html: String,
        fonts: Map<String, ByteArray> = emptyMap()
    ): ByteArray = fromHtml(html, fonts, waitForSelector = null)

    /**
     * Waits for [waitForSelector] before printing. When it is null, waits for
     * the SVG in each standard Mermaid diagram container.
     */
    suspend fun fromHtml(
        html: String,
        fonts: Map<String, ByteArray> = emptyMap(),
        waitForSelector: String?
    ): ByteArray = withContext(Dispatchers.IO) {
        require(waitForSelector == null || waitForSelector.isNotBlank()) { "waitForSelector must not be blank" }
        check(KBrowser.useOsrMode) { "PDF export requires KBrowser to be initialized with OSR enabled" }
        KBCefApp.getInstance()
        val directory = Files.createTempDirectory("kbrowser-pdf-")
        val source = directory.resolve("document.html")
        val output = directory.resolve("document.pdf")
        var client: CefClient? = null
        var browser: CefBrowser? = null
        try {
            Files.writeString(source, "\uFEFF" + html.removePrefix("\uFEFF"))
            val url = source.toUri().toASCIIString()
            val loaded = CompletableDeferred<Unit>()
            val printed = CompletableDeferred<Boolean>()
            withTimeout(60_000) {
                withContext(Dispatchers.Main) {
                    val printClient = CefApp.getInstance().createClient().also { client = it }
                    printClient.addLoadHandler(object : CefLoadHandlerAdapter() {
                        override fun onLoadEnd(browser: CefBrowser, frame: CefFrame, httpStatusCode: Int) {
                            if (frame.isMain && frame.url == url) loaded.complete(Unit)
                        }

                        override fun onLoadError(
                            browser: CefBrowser, frame: CefFrame, errorCode: CefLoadHandler.ErrorCode,
                            errorText: String, failedUrl: String
                        ) {
                            if (frame.isMain && failedUrl == url) {
                                loaded.completeExceptionally(IllegalStateException("Could not load HTML for PDF export: $errorText"))
                            }
                        }
                    })
                    val factory = KBCefOSRHandlerFactory.getInstance()
                    val component = factory.createComponent(false) as KBCefOsrComponent
                    component.setSize(1024, 768)
                    val rendering = CefRendering.CefRenderingWithHandler(factory.createCefRenderHandler(component), component)
                    val printBrowser = printClient.createBrowser(url, rendering, false).also { browser = it }
                    component.setBrowser(printBrowser)
                    printBrowser.createImmediately()
                }
                loaded.await()
                val printBrowser = checkNotNull(browser)
                val ready = withTimeoutOrNull(30_000) {
                    prepareDocument(printBrowser, fonts, waitForSelector)
                    true
                }
                check(ready == true) {
                    val target = waitForSelector ?: "page resources and Mermaid SVGs"
                    "Timed out waiting for PDF content: $target"
                }
                val settings = CefPdfPrintSettings().apply {
                    prefer_css_page_size = true
                    print_background = true
                }
                printBrowser.printToPDF(output.toString(), settings) { _, success ->
                    printed.complete(success)
                }
                check(printed.await()) { "JCEF could not print the document to PDF" }
                Files.readAllBytes(output)
            }
        } finally {
            try {
                withContext(NonCancellable + Dispatchers.Main) {
                    try {
                        browser?.close(true)
                    } finally {
                        client?.dispose()
                    }
                }
            } finally {
                Files.deleteIfExists(output)
                Files.deleteIfExists(source)
                Files.deleteIfExists(directory)
            }
        }
    }

    private suspend fun prepareDocument(browser: CefBrowser, fonts: Map<String, ByteArray>, waitForSelector: String?) {
        val encoder = Base64.getEncoder()
        val sources = JsonArray(fonts.map { (family, bytes) ->
            require(family.isNotBlank() && bytes.isNotEmpty()) { "Each PDF font needs a family name and font data" }
            JsonArray(listOf(JsonPrimitive(family), JsonPrimitive(encoder.encodeToString(bytes))))
        })
        val expression = """
            (async () => {
                if (document.readyState !== 'complete') {
                    await new Promise(resolve => window.addEventListener('load', resolve, { once: true }));
                }
                for (const [family, encoded] of $sources) {
                    try {
                        const bytes = Uint8Array.from(atob(encoded), character => character.charCodeAt(0));
                        const face = new FontFace(family, bytes);
                        await face.loaded;
                        document.fonts.add(face);
                    } catch (error) {
                        return 'Could not load PDF font "' + family + '": ' + error.message;
                    }
                }
                const selector = ${waitForSelector?.let(::JsonPrimitive) ?: "null"};
                const isReady = () => selector
                    ? document.querySelector(selector) !== null
                    : Array.from(document.querySelectorAll('.mermaid')).every(element =>
                        element.matches('svg') || element.querySelector('svg > *') !== null);
                while (!isReady()) {
                    await new Promise(resolve => setTimeout(resolve, 50));
                }
                await Promise.allSettled(Array.from(document.images, image => {
                    if (image.loading === 'lazy') image.loading = 'eager';
                    return image.decode();
                }));
                document.documentElement.getBoundingClientRect();
                await document.fonts.ready;
                return null;
            })()
        """.trimIndent()
        val params = buildJsonObject {
            put("expression", expression)
            put("awaitPromise", true)
            put("returnByValue", true)
        }
        val client = checkNotNull(browser.devToolsClient) { "JCEF DevTools is unavailable for PDF export" }
        val response = suspendCancellableCoroutine { continuation ->
            client.executeDevToolsMethod("Runtime.evaluate", params.toString()).whenComplete { result, error ->
                if (error != null) continuation.resumeWithException(error)
                else continuation.resume(result)
            }
        }
        val result = Json.parseToJsonElement(response).jsonObject
        check("error" !in result && "exceptionDetails" !in result) { "Could not prepare PDF content: $result" }
        val value = result.getValue("result").jsonObject["value"] as? JsonPrimitive
        val error = value?.contentOrNull
        check(error == null) { checkNotNull(error) }
    }
}
