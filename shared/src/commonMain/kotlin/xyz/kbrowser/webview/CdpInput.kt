package xyz.kbrowser.webview

import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import xyz.kbrowser.webview.debug.KBDebug
import xyz.kbrowser.webview.debug.executeCdp
import xyz.kbrowser.webview.debug.DialogAwarePointer

internal class CdpInput(private val debug: KBDebug) {
    suspend fun type(text: String, delayMs: Int = 0) {
        val units = if (delayMs == 0) textRuns else pacedTextRuns
        for (match in units.findAll(text)) {
            when (val value = match.value) {
                "\n", "\r", "\r\n" -> press("Enter")
                "\t" -> press("Tab")
                else -> send("Input.insertText", buildJsonObject { put("text", value) })
            }
            if (delayMs > 0) delay(delayMs.toLong())
        }
    }

    suspend fun press(chord: String) {
        val parts = chord.trim().split('+').map(String::trim)
        val modifiers = parts.dropLast(1).fold(0) { mask, modifier ->
            mask or (modifierBits[modifier.lowercase()] ?: error("Unknown modifier: $modifier"))
        }
        val input = parts.last()
        val normalized = input.lowercase().replace("_", "").replace("-", "")
        val named = namedKeys[normalized]
        val key: String
        val code: String
        val virtualCode: Int
        when {
            named != null -> {
                key = named.first
                code = named.second
                virtualCode = named.third
            }
            normalized.matches(Regex("f([1-9]|1[0-2])")) -> {
                key = normalized.uppercase()
                code = key
                virtualCode = 111 + normalized.drop(1).toInt()
            }
            input.length == 1 && input[0].lowercaseChar() in 'a'..'z' -> {
                val shifted = modifiers and 8 != 0
                key = if (shifted) input.uppercase() else input
                code = "Key" + input.uppercase()
                virtualCode = input[0].uppercaseChar().code
            }
            input.length == 1 && input[0] in '0'..'9' -> {
                key = input
                code = "Digit$input"
                virtualCode = input[0].code
            }
            else -> throw IllegalArgumentException("Unsupported key: $input")
        }
        suspend fun dispatch(type: String) {
            send("Input.dispatchKeyEvent", buildJsonObject {
                put("type", type)
                put("key", key)
                put("code", code)
                put("windowsVirtualKeyCode", virtualCode)
                put("modifiers", modifiers)
                if (type == "keyDown" && modifiers and 6 == 0) {
                    when {
                        key == "Enter" -> put("text", "\r")
                        key.length == 1 -> put("text", key)
                    }
                }
            })
        }
        dispatch("keyDown")
        dispatch("keyUp")
    }

    /** Returns true when the browser paused input to surface a JavaScript dialog. */
    suspend fun mouse(type: String, x: Double, y: Double, dragging: Boolean = false): Boolean {
        fun event(phase: String) = buildJsonObject {
            put("type", phase)
            put("x", x)
            put("y", y)
            if (phase == "mousePressed" || phase == "mouseReleased") {
                put("button", "left")
                put("buttons", if (phase == "mousePressed") 1 else 0)
                put("clickCount", 1)
            } else if (dragging) put("buttons", 1)
        }
        val params = event(type)
        val dialogAware = debug as? DialogAwarePointer
        if (dialogAware != null) {
            val release = if (type == "mousePressed" || dragging) event("mouseReleased").toString() else null
            return dialogAware.dispatchPointer(params.toString(), release)
        }
        send("Input.dispatchMouseEvent", params)
        return false
    }

    private suspend fun send(method: String, params: JsonObject) {
        val value = debug.executeCdp(method, params.toString()) ?: error("CDP command failed: $method")
        var payload = Json.parseToJsonElement(value).jsonObject
        repeat(3) {
            if ("error" in payload) error("Browser rejected $method")
            payload = payload["result"] as? JsonObject ?: return
        }
    }

    companion object {
        private val textRuns = Regex("[^\\r\\n\\t]+|\\r\\n|[\\r\\n\\t]")
        private val pacedTextRuns = Regex("\\r\\n|[\\uD800-\\uDBFF][\\uDC00-\\uDFFF]|[\\s\\S]")
        private val modifierBits = mapOf("alt" to 1, "control" to 2, "ctrl" to 2, "meta" to 4, "cmd" to 4, "shift" to 8)
        private val namedKeys = mapOf(
            "enter" to Triple("Enter", "Enter", 13),
            "tab" to Triple("Tab", "Tab", 9),
            "escape" to Triple("Escape", "Escape", 27),
            "esc" to Triple("Escape", "Escape", 27),
            "backspace" to Triple("Backspace", "Backspace", 8),
            "delete" to Triple("Delete", "Delete", 46),
            "space" to Triple(" ", "Space", 32),
            "home" to Triple("Home", "Home", 36),
            "end" to Triple("End", "End", 35),
            "pageup" to Triple("PageUp", "PageUp", 33),
            "pagedown" to Triple("PageDown", "PageDown", 34),
            "insert" to Triple("Insert", "Insert", 45),
            "arrowleft" to Triple("ArrowLeft", "ArrowLeft", 37),
            "arrowup" to Triple("ArrowUp", "ArrowUp", 38),
            "arrowright" to Triple("ArrowRight", "ArrowRight", 39),
            "arrowdown" to Triple("ArrowDown", "ArrowDown", 40),
            "shift" to Triple("Shift", "ShiftLeft", 16),
            "control" to Triple("Control", "ControlLeft", 17),
            "alt" to Triple("Alt", "AltLeft", 18),
            "meta" to Triple("Meta", "MetaLeft", 91)
        )
    }
}
