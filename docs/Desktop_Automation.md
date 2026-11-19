# Desktop automation setup

KBrowser Desktop automation works through the public `KBPage` SDK. The desktop runtime is JetBrains Runtime **with JCEF**. An ordinary JDK cannot run the JCEF-backed WebView.

## Configure the application JVM

For Compose Desktop, put these arguments in the host application's `build.gradle.kts`. Use a JCEF-enabled JBR to run the app and its Gradle verification tasks.

```kotlin
compose.desktop {
    application {
        jvmArgs += listOf(
            "--enable-native-access=jcef",
            "--add-opens=jcef/com.jetbrains.cef.remote.browser=ALL-UNNAMED",
            "--add-opens=jcef/com.jetbrains.cef.remote=ALL-UNNAMED"
        )
    }
}
```

For an IDE or separate JVM launcher, put the same arguments in that application's VM options. Gradle daemon JVM options alone do not pass these flags to the forked app JVM.

## Enable SDK automation and diagnostics

Call `initializeDesktopAutomation` once at startup before creating a page or mounting a browser. Then call `openAutomationPage` for each background page.

```kotlin
import xyz.kbrowser.webview.KBPage
import xyz.kbrowser.webview.KBrowser
import xyz.kbrowser.webview.initializeKBrowser

suspend fun initializeDesktopAutomation(storageDir: String) {
    KBrowser.initializeConfig(storageDir, useOsr = true)
    initializeKBrowser()
}

suspend fun openAutomationPage(url: String): KBPage {
    val page = KBrowser.newPage(viewportWidth = 1280, viewportHeight = 720)
    page.debug.enable()
    page.loadUrl(url)
    return page
}
```

Use `page.snapshot()`, `page.click(refid)`, `page.scroll(refid, dx, dy)`, and `page.screenshot()`. Enable `page.debug` before actions when you need diagnostics or to handle native JavaScript dialogs through `inspect()` and `respondDialog()`. Desktop CDP uses JCEF in process. No HTTP debug listener or Demo MCP server is required.

## JCEF remote mode

`useOsr` selects off-screen rendering. `-Dkbrowser.jcef.remote=true` selects out-of-process JCEF **when OSR is enabled**. It is an engine startup setting, not an automation switch or a remote-control server. With OSR, macOS defaults to local JCEF and Windows and Linux default to remote JCEF. Set `-Dkbrowser.jcef.remote=false` on the application JVM to explicitly select local JCEF. Keep the macOS default if your automation needs to respond to native `alert`, `confirm`, or `prompt`.

## Mount the automation overlay

For a visible desktop OSR page, create it with `KBrowser.newPage()` and mount `page.webView` in `KBWebView`. The host supplies translated strings and stops or pauses the agent in separate callbacks.

```kotlin
import xyz.kbrowser.webview.AutomationOverlayText
import xyz.kbrowser.webview.setInteractionLocked

page.setInteractionLocked(
    true,
    text = localizedOverlayText, // AutomationOverlayText from the host's resources
    onStop = { stopTask() },
    onTakeover = { pauseTask() }
)
```

The callbacks may suspend. The browser stays locked until the selected callback succeeds. A failure keeps the overlay visible and offers a retry. Use `page.setInteractionLocked(false)` to release the lock programmatically.

[API reference](KBrowser_API_Reference.md) · [中文 API](KBrowser_API_Reference_zh.md) · [Host agent tools](AI_Tools.md)
