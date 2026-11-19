package xyz.kbrowser.jcef

import kotlinx.serialization.json.*
import xyz.kbrowser.webview.AxNode
import xyz.kbrowser.webview.AxTreeData
import xyz.kbrowser.webview.cdpPayload
import xyz.kbrowser.webview.cdpRuntimeValue
import xyz.kbrowser.webview.cdpLoaderId
import org.cef.browser.CefBrowser
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit

/** Fetches the AX hierarchy and enriches DOM-backed nodes with viewport and locator metadata. */
internal object KBCefAxTreeFetcher {

    private const val TIMEOUT_SEC = 15L
    private const val BOX_TIMEOUT_SEC = 5L
    private const val BATCH_SIZE = 80
    private val AX_STATES = setOf("level", "checked", "expanded", "selected", "disabled", "required")

    private class DocumentRefs {
        var loader: String? = null
        var next = 1L
        val refs = mutableMapOf<Int, String>()
    }

    private val browserRefs = WeakHashMap<CefBrowser, DocumentRefs>()

    fun fetch(browser: CefBrowser): AxTreeData {
        // In JBR remote mode the CefBrowser is a RemoteBrowser whose native peer is
        // created asynchronously in the cef_server process. Wait until
        // isNativeBrowserCreated(), otherwise addDevToolsMessageObserver returns null,
        // the CefDevToolsClient stays "closed", and every CDP call fails immediately.
        if (!waitForNativeBrowser(browser)) {
            return AxTreeData()
        }

        val devTools = browser.devToolsClient
        if (devTools == null || devTools.isClosed) {
            return AxTreeData()
        }

        val pageInfo = fetchPageInfoViaCDP(devTools, browser) ?: fetchPageInfoViaJs(devTools)
        if (pageInfo == null) {
            return AxTreeData()
        }

        val loader = documentLoader(devTools) ?: return AxTreeData()
        val documentId = documentId(devTools) ?: return AxTreeData()

        val axJson = try {
            devTools.executeDevToolsMethod("Accessibility.getFullAXTree", "{}")
                .get(TIMEOUT_SEC, TimeUnit.SECONDS)
        } catch (e: Exception) {
            return AxTreeData()
        }
        if (axJson == null) {
            return AxTreeData()
        }

        val axRoot = Json.parseToJsonElement(axJson).jsonObject
        // The response shape differs between modes, so try three layouts:
        //   Remote mode: {"nodes":[...]}
        //   Local mode:  {"result":{"nodes":[...]}}
        //   Possibly:    {"result":{"result":{"nodes":[...]}}}
        val axNodes = axRoot["nodes"]?.jsonArray
            ?: axRoot["result"]?.jsonObject?.get("nodes")?.jsonArray
            ?: axRoot["result"]?.jsonObject?.get("result")?.jsonObject?.get("nodes")?.jsonArray
            ?: return AxTreeData()

        data class SemNode(
            val nodeId: String,
            val backendNodeId: Int?,
            val role: String,
            val name: String,
            val childIds: List<String>,
            val ignored: Boolean,
            val state: Map<String, String>
        )

        val semNodes = axNodes.mapNotNull { node ->
            val obj = node.jsonObject
            val nodeId = obj["nodeId"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val properties = obj["properties"]?.jsonArray.orEmpty().mapNotNull { property ->
                val field = property.jsonObject
                val name = field["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                if (name !in AX_STATES) return@mapNotNull null
                val value = field["value"]?.jsonObject?.get("value") as? JsonPrimitive
                value?.contentOrNull?.let { name to it }
            }.toMap().toMutableMap()
            (obj["value"]?.jsonObject?.get("value") as? JsonPrimitive)?.contentOrNull?.let {
                properties["value"] = it
            }
            val role = obj["role"]?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull.orEmpty()
            SemNode(
                nodeId, obj["backendDOMNodeId"]?.jsonPrimitive?.intOrNull,
                if (role == "IframePresentational") "Iframe" else role,
                obj["name"]?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull.orEmpty(),
                obj["childIds"]?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull },
                obj["ignored"]?.jsonPrimitive?.booleanOrNull == true,
                properties
            )
        }
        val nodeIdToRefid = synchronized(browserRefs) {
            val state = browserRefs.getOrPut(browser) { DocumentRefs() }
            if (state.loader != loader) {
                state.loader = loader
                state.refs.clear()
            }
            val claimedBackendIds = mutableSetOf<Int>()
            semNodes.associate { sem ->
                val backendId = sem.backendNodeId
                val refid = if (backendId != null && !sem.ignored && sem.role != "InlineTextBox" &&
                    sem.role != "StaticText" && claimedBackendIds.add(backendId)
                ) state.refs.getOrPut(backendId) { "r${state.next++}" } else "ax_${sem.nodeId}"
                sem.nodeId to refid
            }
        }
        val resultNodes = mutableMapOf<String, AxNode>()
        for (sem in semNodes) {
            val refid = nodeIdToRefid.getValue(sem.nodeId)
            val childRefids = sem.childIds.mapNotNull(nodeIdToRefid::get)
            resultNodes[sem.nodeId] = AxNode(
                refid = refid, role = sem.role, text = sem.name, isVisible = false,
                nodeId = sem.nodeId, childIds = childRefids, childCount = childRefids.size,
                backendNodeId = sem.backendNodeId?.toLong(), documentBackendNodeId = documentId,
                state = sem.state, ignored = sem.ignored, documentLoaderId = loader
            )
        }

        val selectorFn = """
            function() {
                if (this.nodeType !== 1) return {};
                const selector = (${xyz.kbrowser.webview.JsScripts.BUILD_SELECTOR_CALL_FN}).call(this);
                const css = this.ownerDocument.defaultView.getComputedStyle(this);
                const parent = this.parentElement;
                const pointer = css.cursor === 'pointer' &&
                    (!parent || this.ownerDocument.defaultView.getComputedStyle(parent).cursor !== 'pointer');
                const tab = this.hasAttribute('tabindex') && this.tabIndex >= 0;
                const action = this.hasAttribute('onclick') || this.onclick || pointer ? 'clickable'
                    : this.isContentEditable && !parent?.isContentEditable ? 'editable'
                    : tab ? 'focusable' : null;
                const icon = this.querySelector('svg use, svg[data-icon], svg[id]');
                const iconName = icon?.getAttribute('href')?.split('#').pop()
                    || icon?.getAttribute('data-icon') || icon?.id;
                const key = ['data-testid', 'name', 'id'].find(k => /^(?!.*\d{3})[a-z][\w-]*$/i.test(this.getAttribute(k) || ''));
                const hint = [iconName && 'icon:' + iconName, key && key + ':' + this.getAttribute(key)]
                    .filter(Boolean).map(value => value.slice(0, 48)).join('; ');
                const input = action && this.matches('label, div') &&
                    this.querySelector('input[type="radio"], input[type="checkbox"]');
                let hiddenType, hiddenChecked;
                if (input) {
                    const style = this.ownerDocument.defaultView.getComputedStyle(input);
                    if (input.hidden || style.display === 'none' || style.visibility === 'hidden') {
                        hiddenType = input.type;
                        hiddenChecked = input.indeterminate ? 'mixed' : String(input.checked);
                    }
                }
                const rect = this.getBoundingClientRect();
                const win = this.ownerDocument.defaultView;
                const hit = this.ownerDocument.elementFromPoint(rect.x + rect.width / 2, rect.y + rect.height / 2);
                const blocked = hit && hit !== this && !this.contains(hit) &&
                    !(hit.control === this || hit.closest('label')?.control === this);
                return {
                    selector, interaction: action, hint, hiddenType, hiddenChecked,
                    label: action ? (this.innerText || this.getAttribute('aria-label') || '').trim().slice(0, 100) : '',
                    blocked: !!blocked,
                    scrollable: (/(auto|scroll|overlay)/.test(css.overflowY) && this.scrollHeight > this.clientHeight) ||
                        (/(auto|scroll|overlay)/.test(css.overflowX) && this.scrollWidth > this.clientWidth),
                    x: rect.x + win.scrollX, y: rect.y + win.scrollY, width: rect.width, height: rect.height
                };
            }
        """.trimIndent()

        val backendIdToRefid = semNodes.mapNotNull { sem ->
            val refid = nodeIdToRefid.getValue(sem.nodeId)
            sem.backendNodeId?.takeIf { refid.startsWith("r") }?.let { it to refid }
        }.toMap()
        val enrichable = semNodes.filter {
            it.backendNodeId != null && (!it.ignored || it.role == "StaticText") && it.role != "InlineTextBox"
        }
        for (batch in enrichable.chunked(BATCH_SIZE)) {
            val boxFutures = batch.map { sem ->
                sem to devTools.executeDevToolsMethod(
                    "DOM.getBoxModel",
                    """{"backendNodeId":${sem.backendNodeId}}"""
                )
            }
            val describeFutures = batch.map { sem ->
                sem to devTools.executeDevToolsMethod(
                    "DOM.describeNode",
                    """{"backendNodeId":${sem.backendNodeId}}"""
                )
            }
            val resolveFutures = batch.map { sem ->
                sem to devTools.executeDevToolsMethod(
                    "DOM.resolveNode",
                    """{"backendNodeId":${sem.backendNodeId}}"""
                )
            }

            for (i in batch.indices) {
                val (sem, boxFuture) = boxFutures[i]
                val (_, describeFuture) = describeFutures[i]
                val (_, resolveFuture) = resolveFutures[i]

                val boxJson = try { boxFuture.get(BOX_TIMEOUT_SEC, TimeUnit.SECONDS) } catch (_: Exception) { null }
                val model = boxJson?.let { cdpPayload(it, "model") }?.get("model") as? JsonObject
                val content = (model?.get("content") as? JsonArray)?.takeIf { it.size >= 8 }
                val x = content?.get(0)?.jsonPrimitive?.double?.toInt() ?: 0
                val y = content?.get(1)?.jsonPrimitive?.double?.toInt() ?: 0
                val w = content?.let { (it[4].jsonPrimitive.double - it[0].jsonPrimitive.double).toInt() } ?: 0
                val h = content?.let { (it[5].jsonPrimitive.double - it[1].jsonPrimitive.double).toInt() } ?: 0

                val meta = parseDescribeNodeResponse(describeFuture)

                val dom = try {
                    val resolveJson = resolveFuture.get(BOX_TIMEOUT_SEC, TimeUnit.SECONDS)
                    val objectId = resolveJson?.let { cdpPayload(it, "object") }?.get("object")
                        ?.jsonObject?.get("objectId")?.jsonPrimitive?.contentOrNull
                    if (objectId == null) null else {
                        val escapedId = JsonPrimitive(objectId).toString()
                        try {
                            val callJson = devTools.executeDevToolsMethod(
                                "Runtime.callFunctionOn",
                                """{"objectId":$escapedId,"functionDeclaration":${JsonPrimitive(selectorFn)},"returnByValue":true}"""
                            ).get(BOX_TIMEOUT_SEC, TimeUnit.SECONDS)
                            callJson?.let(::cdpRuntimeValue) as? JsonObject
                        } finally {
                            devTools.executeDevToolsMethod("Runtime.releaseObject", """{"objectId":$escapedId}""")
                        }
                    }
                } catch (_: Exception) { null }
                val state = sem.state.toMutableMap()
                dom?.get("interaction")?.jsonPrimitive?.contentOrNull?.let { state["interaction"] = it }
                if (dom?.get("scrollable")?.jsonPrimitive?.booleanOrNull == true) state["scrollable"] = "true"
                dom?.get("hiddenChecked")?.jsonPrimitive?.contentOrNull?.let { state["checked"] = it }
                val role = if (sem.role == "LabelText" || sem.role == "generic") {
                    dom?.get("hiddenType")?.jsonPrimitive?.contentOrNull ?: sem.role
                } else sem.role
                val name = sem.name.ifBlank { dom?.get("label")?.jsonPrimitive?.contentOrNull.orEmpty() }
                val docX = dom?.get("x")?.jsonPrimitive?.doubleOrNull?.toInt() ?: x
                val docY = dom?.get("y")?.jsonPrimitive?.doubleOrNull?.toInt() ?: y
                val width = dom?.get("width")?.jsonPrimitive?.doubleOrNull?.toInt() ?: w
                val height = dom?.get("height")?.jsonPrimitive?.doubleOrNull?.toInt() ?: h
                val centerX = docX + width / 2
                val centerY = docY + height / 2
                val hasGeometry = width > 0 && height > 0

                // Occlusion is checked only for interactive nodes; containers are skipped,
                // since being covered by a child at their center point is normal.
                val interactiveRoles = setOf("button", "link", "checkbox", "radio", "textbox",
                    "combobox", "menuitem", "tab", "option", "slider", "spinbutton")
                val interactiveTags = setOf("a", "button", "input", "select", "textarea", "label")
                val isInteractive = sem.role.lowercase() in interactiveRoles ||
                    meta.tagName.lowercase() in interactiveTags ||
                    meta.attributes.containsKey("onclick") ||
                    meta.attributes.containsKey("tabindex")
                val occludedBy: String? = if (hasGeometry && (isInteractive || "interaction" in state) && dom?.get("blocked")?.jsonPrimitive?.booleanOrNull == true) {
                    val viewportCx = centerX - pageInfo.scrollX
                    val viewportCy = centerY - pageInfo.scrollY
                    try {
                        val locJson = devTools.executeDevToolsMethod(
                            "DOM.getNodeForLocation",
                            """{"x":$viewportCx,"y":$viewportCy,"includeUserAgentShadowDOM":false}"""
                        ).get(BOX_TIMEOUT_SEC, TimeUnit.SECONDS)
                        if (locJson != null) {
                            val locRoot = Json.parseToJsonElement(locJson).jsonObject
                            val topBackendId = locRoot["backendNodeId"]?.jsonPrimitive?.intOrNull
                                ?: locRoot["result"]?.jsonObject?.get("backendNodeId")?.jsonPrimitive?.intOrNull
                                ?: locRoot["result"]?.jsonObject?.get("result")?.jsonObject?.get("backendNodeId")?.jsonPrimitive?.intOrNull
                            if (topBackendId != null && topBackendId != sem.backendNodeId) {
                                backendIdToRefid[topBackendId] ?: "backend:$topBackendId"
                            } else null
                        } else null
                    } catch (_: Exception) { null }
                } else null

                resultNodes[sem.nodeId] = resultNodes.getValue(sem.nodeId).copy(
                    tagName = meta.tagName, id = meta.id, className = meta.className,
                    role = role, text = name, state = state,
                    isVisible = hasGeometry, x = docX, y = docY, width = width, height = height,
                    centerX = centerX, centerY = centerY,
                    attributes = meta.attributes, selector = dom?.get("selector")?.jsonPrimitive?.contentOrNull.orEmpty(),
                    occludedBy = occludedBy, hint = dom?.get("hint")?.jsonPrimitive?.contentOrNull?.ifBlank { null }
                )
            }
        }

        if (documentLoader(devTools) != loader) return AxTreeData()
        return AxTreeData(
            url             = pageInfo.url,
            innerWidth      = pageInfo.innerWidth,
            innerHeight     = pageInfo.innerHeight,
            scrollX         = pageInfo.scrollX,
            scrollY         = pageInfo.scrollY,
            documentWidth   = pageInfo.docWidth,
            documentHeight  = pageInfo.docHeight,
            devicePixelRatio = pageInfo.dpr,
            totalElements   = resultNodes.size,
            visibleElements = resultNodes.values.count { it.isVisible },
            hiddenElements  = resultNodes.values.count { !it.isVisible },
            iframeCount     = pageInfo.iframeCount,
            nodes           = resultNodes.values.toList()
        )
    }

    private fun documentLoader(devTools: org.cef.browser.CefDevToolsClient): String? = try {
        devTools.executeDevToolsMethod("Page.getFrameTree", "{}")
            .get(TIMEOUT_SEC, TimeUnit.SECONDS)?.let(::cdpLoaderId)
    } catch (_: Exception) {
        null
    }

    private fun documentId(devTools: org.cef.browser.CefDevToolsClient): Long? = try {
        val response = devTools.executeDevToolsMethod("DOM.getDocument", """{"depth":0}""")
            .get(TIMEOUT_SEC, TimeUnit.SECONDS)
        response?.let { cdpPayload(it, "root") }?.get("root")?.jsonObject
            ?.get("backendNodeId")?.jsonPrimitive?.longOrNull
    } catch (_: Exception) {
        null
    }

    private data class NodeMeta(
        val tagName: String,
        val id: String,
        val className: String,
        val attributes: Map<String, String>
    )

    private val EMPTY_META = NodeMeta(tagName = "", id = "", className = "", attributes = emptyMap())

    /**
     * Parses a DOM.describeNode response into tagName/id/className/attributes.
     * Returns empty metadata on failure (the node is not skipped).
     *
     * The response nests inconsistently, so try all three layouts:
     * {"node":{...}} / {"result":{"node":{...}}} / {"result":{"result":{"node":{...}}}}
     */
    private fun parseDescribeNodeResponse(future: java.util.concurrent.CompletableFuture<String>): NodeMeta {
        val json = try {
            future.get(BOX_TIMEOUT_SEC, TimeUnit.SECONDS)
        } catch (e: Exception) { return EMPTY_META } ?: return EMPTY_META

        return try {
            val root = Json.parseToJsonElement(json).jsonObject
            val node = root["node"]?.jsonObject
                ?: root["result"]?.jsonObject?.get("node")?.jsonObject
                ?: root["result"]?.jsonObject?.get("result")?.jsonObject?.get("node")?.jsonObject
                ?: return EMPTY_META

            val tagName = node["nodeName"]?.jsonPrimitive?.content?.lowercase() ?: ""

            // attributes is a flat alternating array: [name, value, name, value, ...]
            val attrsArray = node["attributes"]?.jsonArray
            var id = ""
            var className = ""
            val otherAttrs = mutableMapOf<String, String>()

            if (attrsArray != null) {
                var i = 0
                while (i + 1 < attrsArray.size) {
                    val attrName = attrsArray[i].jsonPrimitive.content
                    val attrValue = attrsArray[i + 1].jsonPrimitive.content
                    when (attrName) {
                        "id" -> id = attrValue
                        "class" -> className = attrValue
                        else -> otherAttrs[attrName] = attrValue
                    }
                    i += 2
                }
            }

            NodeMeta(tagName = tagName, id = id, className = className, attributes = otherAttrs)
        } catch (e: Exception) {
            EMPTY_META
        }
    }

    /**
     * Waits until the RemoteBrowser native peer is created in the cef_server process.
     * Returns true immediately for non-remote (local) browsers, false on timeout.
     */
    private fun waitForNativeBrowser(browser: org.cef.browser.CefBrowser): Boolean {
        return CefNativeReadyLatch.awaitBlocking(browser, TIMEOUT_SEC)
    }

    private data class PageInfo(
        val url: String, val innerWidth: Int, val innerHeight: Int,
        val scrollX: Int, val scrollY: Int,
        val docWidth: Int, val docHeight: Int,
        val dpr: Double, val iframeCount: Int
    )

    /**
     * Fetches page layout info via CDP Page.getLayoutMetrics — pure CDP, no JavaScript.
     * 5s timeout; returns null on failure so the caller can fall back to fetchPageInfoViaJs.
     */
    private fun fetchPageInfoViaCDP(devTools: org.cef.browser.CefDevToolsClient, browser: org.cef.browser.CefBrowser? = null): PageInfo? {
        val json = try {
            devTools.executeDevToolsMethod("Page.getLayoutMetrics", "{}")
                .get(5, TimeUnit.SECONDS)
        } catch (e: Exception) {
            return null
        } ?: return null

        val root = Json.parseToJsonElement(json).jsonObject

        val cssLayoutViewport = root["cssLayoutViewport"]?.jsonObject
            ?: root["result"]?.jsonObject?.get("cssLayoutViewport")?.jsonObject
            ?: root["result"]?.jsonObject?.get("result")?.jsonObject?.get("cssLayoutViewport")?.jsonObject
            ?: return null

        val cssContentSize = root["cssContentSize"]?.jsonObject
            ?: root["result"]?.jsonObject?.get("cssContentSize")?.jsonObject
            ?: root["result"]?.jsonObject?.get("result")?.jsonObject?.get("cssContentSize")?.jsonObject

        // DPR = layoutViewport.clientWidth / cssLayoutViewport.clientWidth
        // (the scale field is page zoom, not the device pixel ratio)
        val layoutViewport = root["layoutViewport"]?.jsonObject
            ?: root["result"]?.jsonObject?.get("layoutViewport")?.jsonObject
            ?: root["result"]?.jsonObject?.get("result")?.jsonObject?.get("layoutViewport")?.jsonObject

        val physW = layoutViewport?.get("clientWidth")?.jsonPrimitive?.double
        val cssW  = cssLayoutViewport["clientWidth"]?.jsonPrimitive?.double
        val dpr = if (physW != null && cssW != null && cssW > 0) physW / cssW else 1.0

        // Page.getLayoutMetrics does not return a URL, so read it from browser.url
        val url = try { browser?.url ?: "" } catch (_: Exception) { "" }

        return PageInfo(
            url         = url,
            innerWidth  = cssLayoutViewport["clientWidth"]?.jsonPrimitive?.int ?: 0,
            innerHeight = cssLayoutViewport["clientHeight"]?.jsonPrimitive?.int ?: 0,
            scrollX     = cssLayoutViewport["pageX"]?.jsonPrimitive?.int ?: 0,
            scrollY     = cssLayoutViewport["pageY"]?.jsonPrimitive?.int ?: 0,
            docWidth    = cssContentSize?.get("contentWidth")?.jsonPrimitive?.int ?: 0,
            docHeight   = cssContentSize?.get("contentHeight")?.jsonPrimitive?.int ?: 0,
            dpr         = dpr,
            iframeCount = 0  // Page.getLayoutMetrics does not report iframe counts
        )
    }

    private fun fetchPageInfoViaJs(devTools: org.cef.browser.CefDevToolsClient): PageInfo? {
        val expr = """JSON.stringify({
            iw:window.innerWidth, ih:window.innerHeight,
            sx:Math.round(window.scrollX), sy:Math.round(window.scrollY),
            dw:document.documentElement.scrollWidth,
            dh:document.documentElement.scrollHeight,
            dpr:window.devicePixelRatio||1,
            ifc:document.querySelectorAll('iframe').length,
            url:window.location.href
        })""".trimIndent().replace("\n", " ")

        val json = try {
            val future = devTools.executeDevToolsMethod(
                "Runtime.evaluate",
                """{"expression":${Json.encodeToString(kotlinx.serialization.json.JsonPrimitive(expr))},"returnByValue":true}"""
            )
            future.get(TIMEOUT_SEC, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            return null
        } catch (e: Exception) {
            return null
        } ?: run {
            return null
        }

        val parsed = Json.parseToJsonElement(json).jsonObject
        val resultObj = parsed["result"]?.jsonObject
        val str = parsed["value"]?.jsonPrimitive?.content
            ?: resultObj?.get("value")?.jsonPrimitive?.content
            ?: resultObj?.get("result")?.jsonObject?.get("value")?.jsonPrimitive?.content
        if (str == null) {
            return null
        }
        val o = Json.parseToJsonElement(str).jsonObject
        return PageInfo(
            url         = o["url"]?.jsonPrimitive?.content ?: "",
            innerWidth  = o["iw"]?.jsonPrimitive?.int ?: 0,
            innerHeight = o["ih"]?.jsonPrimitive?.int ?: 0,
            scrollX     = o["sx"]?.jsonPrimitive?.int ?: 0,
            scrollY     = o["sy"]?.jsonPrimitive?.int ?: 0,
            docWidth    = o["dw"]?.jsonPrimitive?.int ?: 0,
            docHeight   = o["dh"]?.jsonPrimitive?.int ?: 0,
            dpr         = o["dpr"]?.jsonPrimitive?.double ?: 1.0,
            iframeCount = o["ifc"]?.jsonPrimitive?.int ?: 0
        )
    }

}
