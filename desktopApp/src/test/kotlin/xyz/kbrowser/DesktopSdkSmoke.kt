package xyz.kbrowser

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import xyz.kbrowser.webview.KBWebView
import xyz.kbrowser.webview.JvmWebView
import xyz.kbrowser.webview.KBPage
import xyz.kbrowser.webview.KBrowser
import xyz.kbrowser.webview.OperationResult
import xyz.kbrowser.webview.PageReadFormat
import xyz.kbrowser.webview.SnapshotMode
import xyz.kbrowser.webview.SnapshotOptions
import xyz.kbrowser.webview.debug.DialogType
import xyz.kbrowser.webview.initializeKBrowser
import xyz.kbrowser.webview.isAutomationActive
import xyz.kbrowser.webview.toTextSnapshot
import xyz.kbrowser.webview.toYamlSnapshot
import org.cef.CefApp
import java.nio.file.Files
import javax.swing.JFrame
import kotlin.io.path.writeText
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val status = try {
        val useOsr = "--windowed" !in args
        runBlocking { runSdkSmoke(useOsr, mount = !useOsr || "--mounted" in args) }
        0
    } catch (error: Exception) {
        error.printStackTrace()
        1
    }
    // Swing keeps the test launcher alive after the off-screen page is closed.
    exitProcess(status)
}

private suspend fun runSdkSmoke(useOsr: Boolean, mount: Boolean) {
    val temp = Files.createTempDirectory("kbrowser-sdk-smoke-")
    val fixture = temp.resolve("fixture.html")
    fixture.writeText(TEST_PAGE)
    KBrowser.initializeConfig(temp.resolve("profile").toString(), useOsr = useOsr)
    withContext(Dispatchers.Main) { initializeKBrowser() }
    var window: JFrame? = null
    try {
        withTimeout(60_000) {
            val page = if (useOsr) KBrowser.newPage(viewportWidth = 1280, viewportHeight = 720)
                else KBrowser.newPage()
            val view = page.webView as JvmWebView
            if (mount) {
                withContext(Dispatchers.Main) {
                    window = JFrame("KBrowser desktop SDK test").apply {
                        add(ComposePanel().apply { setContent { KBWebView(page.webView, Modifier.fillMaxSize()) } })
                        setSize(1080, 720)
                        setLocationByPlatform(true)
                        isVisible = true
                    }
                }
            }
            page.debug.enable()
            page.setInteractionLocked(true)
            check(page.isAutomationActive)
            page.loadUrl(fixture.toUri().toString())
            check(view.isOSR == useOsr) { "Expected isOSR=$useOsr, actual=${view.isOSR}" }
            page.waitFor(selector = "[data-startup-alert-returned]")
            if (CefApp.isRemoteEnabled()) {
                check(page.evaluateJavascript("String(window.alert).includes('[native code]')") == "false")
            }
            check(page.debug.inspect().activeDialog == null)
            page.setInteractionLocked(false)
            check(!page.isAutomationActive)
            verify(page)
            println("Verified actual JCEF mode: isOSR=${view.isOSR}")
        }
    } finally {
        withContext(Dispatchers.Main) {
            KBrowser.shutdown()
            window?.dispose()
        }
    }
}

private suspend fun verify(page: KBPage) {
    val names = setOf("浮窗", "加载更多列表", "横向列表", "浮窗页脚", "提交", "原生提示", "原生确认", "原生输入", "礼品包装")
    page.waitFor(selector = "#popup")
    val reading = page.readPage()
    check(reading.title == "KBPage SDK smoke" && reading.url.endsWith(".html"))
    check("# Reading guide" in reading.content && "Visible & current" in reading.content)
    check("- First item" in reading.content && "    println(1)" in reading.content)
    check("https://example.test/docs" in reading.content)
    check("Hidden content" !in reading.content && "Navigation chrome" !in reading.content)
    val plain = page.readPage(PageReadFormat.TEXT, "#reading")
    check(plain.content.startsWith("Reading guide") && "Visible & current" in plain.content)
    check("https://example.test/docs" !in plain.content)
    check(page.readPage(maxCharacters = 8).let { it.truncated && it.content.length <= 8 })
    check(runCatching { page.readPage(selector = "#no-such-section") }.exceptionOrNull() is IllegalArgumentException)
    // Native windows can report load complete before Chromium publishes their AX tree.
    val refs = withTimeout(10_000) {
        var result: Map<String, String>
        do {
            val snapshot = page.snapshot(SnapshotMode.CLEAN, SnapshotOptions(interactive = true))
            result = snapshot.rawTree.nodes
                .filter { !it.ignored && it.text in names && "refid: \"${it.refid}\"" in snapshot.yaml }
                .associate { it.text to it.refid }
            check(result.values.all { "[ref=$it]" in snapshot.text })
            if (!result.keys.containsAll(names)) delay(75)
        } while (!result.keys.containsAll(names))
        result
    }
    fun ref(name: String): String = refs.getValue(name)
    val popup = ref("浮窗")
    val list = ref("加载更多列表")
    val wide = ref("横向列表")
    val footer = ref("浮窗页脚")
    val submit = ref("提交")
    val checked = ref("礼品包装")

    val zero = Positions(0, 0, 0, 0, 0)
    check(page.positions() == zero)
    check(page.scrollPage(0, 250).success)
    check(page.positions() == zero.copy(page = 250))
    check(page.scroll(popup, 0, 50).success)
    check(page.positions() == zero.copy(page = 250, popup = 50))
    check(page.scroll(list, 0, 2000).success)
    page.waitFor(selector = "#loaded")
    check("Loaded result" in page.readPage(PageReadFormat.TEXT, "#results").content)
    val loaded = page.positions()
    check(loaded.list > 0 && loaded == zero.copy(page = 250, popup = 50, list = loaded.list, loaded = 1))
    check(page.scroll(wide, 100, 0).success)
    check(page.positions() == loaded.copy(wide = 100))
    check(page.scroll(list, 0, 2000).success)
    val bottom = page.positions()
    val boundary = page.scroll(list, 0, 2000)
    check(boundary is OperationResult.Success && "unchanged" in boundary.detail)
    check(page.positions() == bottom)
    check(page.scrollIntoView(footer).success)
    val after = page.positions()
    check(after.popup > bottom.popup && after == bottom.copy(popup = after.popup))
    check(page.readElement(checked, "id").getValue("checked").jsonPrimitive.boolean)
    check(page.readElement(checked, "id").getValue("attribute").jsonPrimitive.content == "gift")

    val intercepted = page.click(submit)
    check(intercepted is OperationResult.Failure && "intercepted" in intercepted.reason) { intercepted }
    val rawTree = page.snapshot(SnapshotMode.CLEAN).rawTree
    val withBlocker = rawTree.copy(nodes = rawTree.nodes.map { node ->
        if (node.refid == submit) node.copy(occludedBy = "backend:314") else node
    })
    check(withBlocker.toTextSnapshot(SnapshotMode.CLEAN).lineSequence().any {
        "[ref=$submit]" in it && "[occludedBy=backend:314]" in it
    })
    check("occludedBy: \"backend:314\"" in withBlocker.toYamlSnapshot(SnapshotMode.CLEAN))
    check(page.evaluateJavascript("window.hits") == "0")
    page.evaluateJavascript("document.getElementById('blocker').remove()")

    suspend fun respondToDialog(name: String, type: DialogType, message: String, prompt: String? = null) {
        val interrupted = page.click(ref(name))
        check(interrupted is OperationResult.Success && !interrupted.verified) { "$type: $interrupted" }
        val dialog = page.debug.inspect().activeDialog
        check(dialog?.type == type && dialog.message == message) { "Expected $type: $dialog" }
        check(page.debug.respondDialog(accept = true, promptText = prompt)) { "Could not respond to $type" }
    }

    check(page.evaluateJavascript("String(window.alert).includes('[native code]')") == "true")
    page.setInteractionLocked(true)
    check(page.isAutomationActive)
    val clickDuringAutomation = page.click(ref("原生提示"))
    check(clickDuringAutomation is OperationResult.Success && clickDuringAutomation.verified) { clickDuringAutomation }
    check(page.evaluateJavascript("window.alertDismissed") == "true")
    check(page.debug.inspect().activeDialog == null)
    page.setInteractionLocked(false)
    check(!page.isAutomationActive)
    check(page.evaluateJavascript("String(window.alert).includes('[native code]')") == "true")
    if (!CefApp.isRemoteEnabled()) {
        respondToDialog("原生提示", DialogType.ALERT, "SDK test alert")
        respondToDialog("原生确认", DialogType.CONFIRM, "SDK test confirm")
        check(page.evaluateJavascript("window.answer") == "true")
        respondToDialog("原生输入", DialogType.PROMPT, "SDK test prompt", prompt = "SDK answer")
        check(page.evaluateJavascript("window.promptAnswer") == "SDK answer")
    }
    check(page.click(submit).success)
    check(page.evaluateJavascript("window.hits") == "1")
    val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
    val screenshot = requireNotNull(page.screenshot())
    check(screenshot.take(4) == png.toList())
    println("KBPage SDK passed: nested scrolling, boundaries, live reads, occlusion, automation alert suppression, and screenshots.")
}

private data class Positions(val page: Int, val popup: Int, val list: Int, val wide: Int, val loaded: Int)

private suspend fun KBPage.positions(): Positions {
    val result = evaluateJavascript("""
        JSON.stringify({page: window.scrollY, popup: document.getElementById('popup').scrollTop,
            list: document.getElementById('results').scrollTop, wide: document.getElementById('wide').scrollLeft,
            loaded: Number(!!document.getElementById('loaded'))})
    """.trimIndent().replace("\n", " "))
    val obj = Json.parseToJsonElement(result).jsonObject
    fun number(key: String) = obj.getValue(key).jsonPrimitive.int
    return Positions(number("page"), number("popup"), number("list"), number("wide"), number("loaded"))
}

private val TEST_PAGE = """
    <!doctype html><meta charset="utf-8"><title>KBPage SDK smoke</title>
    <style>
    body { min-height: 2500px; }
    #popup { position: fixed; left: 40px; top: 80px; width: 480px; height: 340px; overflow: auto; background: white; }
    #results { height: 120px; overflow: auto; }
    #wide { width: 240px; overflow: auto; }
    #wide > div { width: 1000px; }
    #actions { position: fixed; left: 600px; top: 100px; display: flex; gap: 16px; height: 42px; }
    #blocker { position: absolute; z-index: 1; left: 0; top: 0; width: 96px; height: 42px; background: white; }
    #submit { width: 96px; }
    #reading { position: absolute; top: 1500px; }
    </style>
    <section id="popup" role="dialog" aria-label="浮窗">
      <section id="results" aria-label="加载更多列表"><div style="height: 500px">Initial results</div></section>
      <section id="wide" aria-label="横向列表"><div>Wide content</div></section>
      <div style="height: 700px"></div>
      <button>浮窗页脚</button>
    </section>
    <section id="actions">
      <button id="submit">提交</button><div id="blocker"></div>
      <button onmousedown="alert('SDK test alert'); window.alertDismissed = true">原生提示</button>
      <button onmousedown="window.answer = confirm('SDK test confirm')">原生确认</button>
      <button onmousedown="window.promptAnswer = prompt('SDK test prompt')">原生输入</button>
      <input id="gift" type="checkbox" aria-label="礼品包装">
    </section>
    <nav>Navigation chrome</nav>
    <main id="reading">
      <h1>Reading guide</h1>
      <p>Visible &amp; current <a href="https://example.test/docs">documentation</a></p>
      <p style="display:none">Hidden content</p>
      <ul><li>First item</li><li>Second item</li></ul>
      <pre><code>fun run() {
        println(1)
    }</code></pre>
    </main>
    <script>
    alert('SDK startup alert');
    document.body.dataset.startupAlertReturned = '';
    window.hits = 0;
    document.getElementById('submit').addEventListener('click', () => ++window.hits);
    document.getElementById('gift').checked = true;
    const list = document.getElementById('results');
    list.addEventListener('scroll', () => {
        if (document.getElementById('loaded') || list.scrollTop + list.clientHeight < list.scrollHeight - 2) return;
        const item = document.createElement('div');
        item.id = 'loaded';
        item.style.height = '200px';
        item.textContent = 'Loaded result';
        list.append(item);
    });
    </script>
""".trimIndent()
