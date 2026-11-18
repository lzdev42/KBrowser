package xyz.kbrowser.webview

import kotlinx.serialization.json.*
import xyz.kbrowser.webview.debug.KBDebug

internal fun cdpPayload(response: String, field: String): JsonObject? {
    var payload = Json.parseToJsonElement(response) as? JsonObject ?: return null
    repeat(3) {
        if ("error" in payload) return null
        if (field in payload) return payload
        payload = payload["result"] as? JsonObject ?: return null
    }
    return null
}

internal fun cdpLoaderId(response: String): String? =
    cdpPayload(response, "frameTree")?.get("frameTree")?.jsonObject
        ?.get("frame")?.jsonObject?.get("loaderId")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

internal fun cdpRuntimeValue(response: String): JsonElement? {
    var payload = Json.parseToJsonElement(response) as? JsonObject
    repeat(3) {
        if (payload?.containsKey("exceptionDetails") == true || payload?.containsKey("error") == true) return null
        val inner = payload?.get("result") as? JsonObject
        inner?.get("value")?.let { return it }
        payload = inner
    }
    return null
}

internal class LiveRef(private val debug: KBDebug, private val node: AxNode, private val uniqueLabel: Boolean) {
    private var resolvedBackendId: Long? = null
    private suspend fun command(method: String, params: JsonObject): String =
        debug.executeCdp(method, params.toString()) ?: error("CDP command failed: $method")

    private suspend fun checkDocument() {
        val loader = cdpLoaderId(command("Page.getFrameTree", buildJsonObject {}))
        if (loader == null || loader != node.documentLoaderId) {
            throw ElementNotFoundException(node.refid)
        }
    }

    // The DOM identity is resolved again for each command. No selector or cached coordinates
    // participate in targeting, even if another matching element has moved into the old position.
    private suspend fun call(backendId: Long, body: String, args: List<JsonElement>): JsonObject? {
        val response = command("DOM.resolveNode", buildJsonObject { put("backendNodeId", backendId) })
        val id = (cdpPayload(response, "object")?.get("object") as? JsonObject)
            ?.get("objectId")?.jsonPrimitive?.contentOrNull ?: return null
        return try {
            val result = command("Runtime.callFunctionOn", buildJsonObject {
                put("objectId", id)
                put("functionDeclaration", "async function(...args) { if (!this.isConnected) return { detached: true }; $body }")
                put("awaitPromise", true)
                put("returnByValue", true)
                putJsonArray("arguments") { args.forEach { add(buildJsonObject { put("value", it) }) } }
            })
            val value = cdpRuntimeValue(result) as? JsonObject ?: error("Invalid DOM reply for ${node.refid}")
            if (value["detached"]?.jsonPrimitive?.booleanOrNull == true) null else value
        } finally {
            debug.executeCdp("Runtime.releaseObject", buildJsonObject { put("objectId", id) }.toString())
        }
    }

    suspend fun run(body: String, vararg args: JsonElement): JsonObject {
        checkDocument()
        val original = resolvedBackendId ?: requireNotNull(node.backendNodeId)
        val result = call(original, body, args.toList())
        if (result != null) {
            resolvedBackendId = original
            return result
        }
        if (resolvedBackendId != null || !uniqueLabel) throw ElementNotFoundException(node.refid)
        val response = command("Accessibility.getFullAXTree", buildJsonObject {})
        val nodes = cdpPayload(response, "nodes")?.get("nodes") as? JsonArray
        val candidates = nodes.orEmpty().filter { entry ->
            val ax = entry.jsonObject
            ax["ignored"]?.jsonPrimitive?.booleanOrNull != true &&
                ax["role"]?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull == node.role &&
                ax["name"]?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull == node.text
        }
        val replacement = candidates.singleOrNull()?.jsonObject?.get("backendDOMNodeId")
            ?.jsonPrimitive?.longOrNull ?: throw ElementNotFoundException(node.refid)
        checkDocument()
        return call(replacement, body, args.toList())?.also { resolvedBackendId = replacement }
            ?: throw ElementNotFoundException(node.refid)
    }

    suspend fun point(scroll: Boolean = true, requireEnabled: Boolean = true): JsonObject =
        run(POINT, JsonPrimitive(scroll), JsonPrimitive(requireEnabled))

    suspend fun upload(paths: List<String>) {
        val state = run("return { fileInput: this.matches('input[type=file]') };")
        require(state["fileInput"]?.jsonPrimitive?.booleanOrNull == true) { "Ref is not a file input" }
        checkDocument()
        val response = command("DOM.setFileInputFiles", buildJsonObject {
            put("backendNodeId", requireNotNull(resolvedBackendId))
            putJsonArray("files") { paths.forEach { add(JsonPrimitive(it)) } }
        })
        checkCommandReply(response, "DOM.setFileInputFiles")
    }

    suspend fun mouse(type: String, x: Double, y: Double, dx: Int = 0, dy: Int = 0, dragging: Boolean = false) {
        val response = command("Input.dispatchMouseEvent", buildJsonObject {
            put("type", type)
            put("x", x)
            put("y", y)
            when (type) {
                "mousePressed", "mouseReleased" -> {
                    put("button", "left")
                    put("buttons", if (type == "mousePressed") 1 else 0)
                    put("clickCount", 1)
                }
                "mouseMoved" -> if (dragging) put("buttons", 1)
                "mouseWheel" -> {
                    put("deltaX", dx)
                    put("deltaY", dy)
                }
            }
        })
        checkCommandReply(response, type)
    }

    private fun checkCommandReply(response: String, action: String) {
        var payload = Json.parseToJsonElement(response) as? JsonObject
            ?: error("Invalid browser response for $action")
        repeat(3) {
            if ("error" in payload) error("Browser rejected $action")
            payload = payload["result"] as? JsonObject ?: return
        }
    }

    companion object {
        // Resolve and scroll the element itself, including nested scroll containers. Test
        // the resulting point against the exact DOM element (or its composed descendants).
        private val POINT = """
            const el = this;
            const doc = el.ownerDocument;
            const win = doc.defaultView;
            const measure = () => {
                const r = el.getBoundingClientRect();
                return { x: r.left + r.width / 2, y: r.top + r.height / 2, width: r.width, height: r.height };
            };
            const before = measure();
            if (args[0]) {
                if (el.scrollIntoViewIfNeeded) el.scrollIntoViewIfNeeded(true);
                else el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' });
                for (let current = win; current.frameElement; current = current.parent) {
                    current.frameElement.scrollIntoView({ block: 'nearest', inline: 'nearest', behavior: 'instant' });
                }
            }
            let point = measure();
            if (before.x !== point.x || before.y !== point.y) {
                for (let i = 0; i < 5; i++) {
                    await new Promise(resolve => {
                        win.requestAnimationFrame(() => win.requestAnimationFrame(resolve));
                        win.setTimeout(resolve, 100);
                    });
                    const next = measure();
                    const stable = point.x === next.x && point.y === next.y;
                    point = next;
                    if (stable) break;
                }
            }
            if (!el.isConnected) return { detached: true };
            let { x, y } = point;
            const { width, height } = point;
            if (width <= 0 || height <= 0 || ['hidden', 'collapse'].includes(win.getComputedStyle(el).visibility))
                return { reason: 'target is not visible' };
            if (args[1] && (el.matches(':disabled') || el.closest('[aria-disabled="true"]')))
                return { reason: 'target is disabled' };
            if (x < 0 || y < 0 || x >= win.innerWidth || y >= win.innerHeight)
                return { reason: 'target center is outside the viewport' };
            let hit = doc.elementFromPoint(x, y);
            while (hit && hit.shadowRoot) {
                const inner = hit.shadowRoot.elementFromPoint(x, y);
                if (!inner || inner === hit) break;
                hit = inner;
            }
            let matched = false;
            for (let cur = hit; cur; cur = cur.assignedSlot || cur.parentNode || cur.host) {
                if (cur === el) { matched = true; break; }
            }
            const label = hit && hit.closest('label');
            if (!matched && (!label || label.control !== el))
                return { reason: hit ? 'click intercepted by ' + hit.localName + (hit.id ? '#' + hit.id : '') : 'no element at click point' };
            for (let current = win; current !== current.top; current = current.parent) {
                const frame = current.frameElement;
                if (!frame) return { reason: 'cross-origin frame requires a separate CDP session' };
                const rect = frame.getBoundingClientRect();
                const scaleX = frame.offsetWidth ? rect.width / frame.offsetWidth : 1;
                const scaleY = frame.offsetHeight ? rect.height / frame.offsetHeight : 1;
                const style = frame.ownerDocument.defaultView.getComputedStyle(frame);
                const paddingLeft = parseFloat(style.paddingLeft) || 0;
                const paddingTop = parseFloat(style.paddingTop) || 0;
                const paddingRight = parseFloat(style.paddingRight) || 0;
                const paddingBottom = parseFloat(style.paddingBottom) || 0;
                x = rect.left + (frame.clientLeft + paddingLeft +
                    x * (frame.clientWidth - paddingLeft - paddingRight) / current.innerWidth) * scaleX;
                y = rect.top + (frame.clientTop + paddingTop +
                    y * (frame.clientHeight - paddingTop - paddingBottom) / current.innerHeight) * scaleY;
                if (frame.ownerDocument.elementFromPoint(x, y) !== frame)
                    return { reason: 'click intercepted outside the target frame' };
            }
            return { ...point, x, y };
        """.trimIndent()
    }
}

internal suspend fun snapshotScope(
    debug: KBDebug, documentId: Long, loaderId: String, selector: String
): Set<Long> {
    suspend fun result(method: String, field: String, params: JsonObject): JsonObject =
        debug.executeCdp(method, params.toString())?.let { cdpPayload(it, field) }
            ?: error("Could not resolve snapshot selector: $selector")

    suspend fun checkLoader() {
        check(debug.executeCdp("Page.getFrameTree", "{}")?.let(::cdpLoaderId) == loaderId) {
            "Document changed during snapshot"
        }
    }
    checkLoader()
    val root = result("DOM.getDocument", "root", buildJsonObject { put("depth", 0) })
        .getValue("root").jsonObject
    check(root["backendNodeId"]?.jsonPrimitive?.longOrNull == documentId) { "Document changed during snapshot" }
    val match = result("DOM.querySelector", "nodeId", buildJsonObject {
        put("nodeId", root.getValue("nodeId"))
        put("selector", selector)
    }).getValue("nodeId").jsonPrimitive.int
    require(match != 0) { "Selector matched no elements: $selector" }
    val subtree = result("DOM.describeNode", "node", buildJsonObject {
        put("nodeId", match)
        put("depth", -1)
        put("pierce", true)
    }).getValue("node").jsonObject

    val ids = mutableSetOf<Long>()
    val pending = ArrayDeque<JsonObject>()
    pending.add(subtree)
    while (pending.isNotEmpty()) {
        val node = pending.removeLast()
        node["backendNodeId"]?.jsonPrimitive?.longOrNull?.let(ids::add)
        for (key in listOf("children", "shadowRoots", "pseudoElements")) {
            (node[key] as? JsonArray)?.forEach { child -> (child as? JsonObject)?.let(pending::add) }
        }
        (node["contentDocument"] as? JsonObject)?.let(pending::add)
    }
    checkLoader()
    return ids
}
