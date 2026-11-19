package xyz.kbrowser.jcef

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import xyz.kbrowser.webview.AutomationOverlayText
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.KeyboardFocusManager
import java.awt.RadialGradientPaint
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.HierarchyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.Point2D
import java.awt.geom.RoundRectangle2D
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JLayeredPane
import javax.swing.JPanel
import javax.swing.Timer
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class AutomationAction { STOP, TAKEOVER }

internal class KBAutomationLayer(private val browser: KBCefOsrComponent) : JLayeredPane() {
    private class Lock(
        val onStop: (suspend () -> Unit)?,
        val onTakeover: (suspend () -> Unit)?,
        val onReleased: () -> Unit
    )

    @Volatile private var lock: Lock? = null
    val isLocked: Boolean get() = lock != null
    private val cover = AutomationCover(::runAction)
    private var pendingAction: Job? = null
    private var focusableBeforeLock = browser.isFocusable

    init {
        setLayer(browser, DEFAULT_LAYER.toInt())
        setLayer(cover, PALETTE_LAYER.toInt())
        add(browser)
        add(cover)
    }

    override fun getPreferredSize() = browser.preferredSize

    override fun isOptimizedDrawingEnabled(): Boolean = !cover.isVisible

    override fun doLayout() {
        browser.setBounds(0, 0, width, height)
        cover.setBounds(0, 0, width, height)
        cover.doLayout()
    }

    fun setLocked(
        locked: Boolean,
        onStop: (suspend () -> Unit)? = null,
        onTakeover: (suspend () -> Unit)? = null,
        text: AutomationOverlayText = AutomationOverlayText(),
        onReleased: () -> Unit = {}
    ) {
        pendingAction?.cancel()
        pendingAction = null
        val wasLocked = isLocked
        lock = if (locked) Lock(onStop, onTakeover, onReleased) else null
        browser.userInteractionLocked = locked
        cover.setLocked(locked, stopAvailable = onStop != null, text = text)
        if (locked && !wasLocked) {
            val hadBrowserFocus = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner === browser
            focusableBeforeLock = browser.isFocusable
            if (hadBrowserFocus) cover.focusTakeover()
            browser.isFocusable = false
        } else if (!locked && wasLocked) {
            browser.isFocusable = focusableBeforeLock
        }
        if (wasLocked != locked) repaint()
    }

    fun pointer(x: Double, y: Double, pressed: Boolean) {
        if (isLocked) cover.pointer(x, y, pressed)
    }

    private fun runAction(action: AutomationAction) {
        val current = lock ?: return
        if (pendingAction != null) return
        val callback = when (action) {
            AutomationAction.STOP -> current.onStop ?: return
            AutomationAction.TAKEOVER -> current.onTakeover
        }
        cover.updateActions(current.onStop != null, pending = action)
        pendingAction = CoroutineScope(Dispatchers.Main).launch(start = CoroutineStart.LAZY) {
            try {
                callback?.invoke()
                if (lock === current) {
                    pendingAction = null
                    setLocked(false)
                    current.onReleased()
                    browser.requestFocusInWindow()
                }
            } catch (error: CancellationException) {
                if (lock === current) cover.updateActions(current.onStop != null)
                throw error
            } catch (error: Exception) {
                if (lock === current) cover.updateActions(current.onStop != null, failed = action)
                System.err.println("KBrowser automation action ${action.name} failed: ${error.message}")
            } finally {
                if (lock === current) pendingAction = null
            }
        }
        pendingAction?.start()
    }
}

private class AutomationCover(onAction: (AutomationAction) -> Unit) : JPanel(null) {
    private data class Sample(val x: Double, val y: Double, val time: Long)
    private val trail = ArrayDeque<Sample>()
    private val taps = ArrayDeque<Sample>()
    private var pointer: Sample? = null
    private var target: Sample? = null
    private var time = 0L
    private var glow: Point2D.Float? = null
    private var pointerDamage: Rectangle? = null
    private val timer = Timer(33) { advance() }
    private val dock = Rectangle()
    private var text = AutomationOverlayText()
    private val status = JLabel().apply {
        foreground = Color(225, 229, 241)
        font = font.deriveFont(Font.PLAIN, 12f)
    }
    private val stop = ActionButton(AutomationAction.STOP) { onAction(AutomationAction.STOP) }
    private val takeover = ActionButton(AutomationAction.TAKEOVER) { onAction(AutomationAction.TAKEOVER) }

    private class ActionButton(private val action: AutomationAction, onClick: () -> Unit) : JButton() {
        init {
            isOpaque = false
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = false
            isRolloverEnabled = true
            foreground = if (action == AutomationAction.STOP) Color(233, 227, 237) else Color(23, 26, 39)
            font = font.deriveFont(Font.BOLD, 12f)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addActionListener { onClick() }
        }

        override fun paintComponent(g: Graphics) {
            val graphics = g.create() as Graphics2D
            try {
                graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                graphics.color = when {
                    !isEnabled -> Color(47, 50, 65)
                    action == AutomationAction.STOP && model.isPressed -> Color(84, 49, 66)
                    action == AutomationAction.STOP && model.isRollover -> Color(72, 50, 66)
                    action == AutomationAction.STOP -> Color(43, 42, 57)
                    model.isPressed -> Color(194, 200, 252)
                    model.isRollover -> Color(228, 231, 255)
                    else -> Color(248, 249, 255)
                }
                graphics.fillRoundRect(0, 0, width, height, 14, 14)
                if (isFocusOwner) {
                    graphics.color = Color(132, 144, 239)
                    graphics.drawRoundRect(1, 1, width - 3, height - 3, 13, 13)
                }
                super.paintComponent(graphics)
            } finally {
                graphics.dispose()
            }
        }
    }

    init {
        isOpaque = false
        isVisible = false
        add(status)
        add(stop)
        add(takeover)
        val shield = object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = e.consume()
            override fun mousePressed(e: MouseEvent) = e.consume()
            override fun mouseReleased(e: MouseEvent) = e.consume()
            override fun mouseMoved(e: MouseEvent) = e.consume()
            override fun mouseDragged(e: MouseEvent) = e.consume()
            override fun mouseWheelMoved(e: MouseWheelEvent) = e.consume()
        }
        addMouseListener(shield)
        addMouseMotionListener(shield)
        addMouseWheelListener(shield)
        addHierarchyListener {
            if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) updateTimer()
        }
    }

    override fun doLayout() {
        val stopWidth = maxOf(88, stop.preferredSize.width + 8)
        val takeoverWidth = maxOf(96, takeover.preferredSize.width + 8)
        val actionsWidth = stopWidth + takeoverWidth + 6
        val statusWidth = status.preferredSize.width + 52
        val available = (width - 20).coerceAtLeast(0)
        status.isVisible = available >= actionsWidth + statusWidth + 12
        val dockWidth = minOf(available, actionsWidth + 12 + if (status.isVisible) statusWidth else 0)
        val dockHeight = minOf(46, height)
        dock.setBounds((width - dockWidth) / 2, (height - dockHeight - 20).coerceAtLeast(0), dockWidth, dockHeight)
        val actionSpace = (dockWidth - 18 - if (status.isVisible) statusWidth else 0).coerceAtLeast(0)
        val stopSize = if (actionSpace >= stopWidth + takeoverWidth) stopWidth else minOf(stopWidth, actionSpace / 2)
        val takeoverSize = minOf(takeoverWidth, actionSpace - stopSize)
        val buttonHeight = (dock.height - 12).coerceAtLeast(0)
        takeover.setBounds(dock.x + dock.width - takeoverSize - 6, dock.y + 6, takeoverSize, buttonHeight)
        stop.setBounds(takeover.x - stopSize - 6, takeover.y, stopSize, buttonHeight)
        status.setBounds(dock.x + 28, dock.y, (stop.x - dock.x - 40).coerceAtLeast(0), dock.height)
    }

    fun setLocked(locked: Boolean, stopAvailable: Boolean, text: AutomationOverlayText) {
        if (locked) {
            this.text = text
            status.text = text.status
            updateActions(stopAvailable)
        }
        isVisible = locked
        updateTimer()
    }

    fun focusTakeover() { takeover.requestFocusInWindow() }

    fun updateActions(stopAvailable: Boolean, pending: AutomationAction? = null, failed: AutomationAction? = null) {
        val oldBounds = Rectangle(dock)
        fun update(button: JButton, action: AutomationAction, available: Boolean) {
            button.text = when (action) {
                AutomationAction.STOP -> when (action) {
                    pending -> text.stopping
                    failed -> text.stopFailed
                    else -> text.stop
                }
                AutomationAction.TAKEOVER -> when (action) {
                    pending -> text.takingOver
                    failed -> text.takeoverFailed
                    else -> text.takeover
                }
            }
            button.isEnabled = available && pending == null
        }
        update(stop, AutomationAction.STOP, stopAvailable)
        update(takeover, AutomationAction.TAKEOVER, true)
        stop.toolTipText = if (stopAvailable) stop.text else text.stopUnavailable
        takeover.toolTipText = takeover.text
        status.toolTipText = text.status
        doLayout()
        val dirty = oldBounds.union(dock)
        dirty.grow(10, 10)
        repaint(dirty)
    }

    private fun updateTimer() {
        if (isShowing) {
            if (!timer.isRunning) {
                time = now()
                glow = glowAt(time)
                timer.start()
            }
        } else {
            timer.stop()
            pointer = null
            target = null
            trail.clear()
            taps.clear()
            pointerDamage = null
        }
    }

    fun pointer(x: Double, y: Double, pressed: Boolean) {
        if (!isShowing || x !in 0.0..width.toDouble() || y !in 0.0..height.toDouble()) return
        val sample = Sample(x, y, now())
        target = sample
        if (pointer == null) pointer = sample
        if (pressed) {
            if (taps.size == 4) taps.removeFirst()
            taps.addLast(sample)
        }
    }

    private fun advance() {
        time = now()
        val nextGlow = glowAt(time)
        glow?.let { repaint(damage(it.x.toDouble(), it.y.toDouble(), GLOW_RADIUS)) }
        repaint(damage(nextGlow.x.toDouble(), nextGlow.y.toDouble(), GLOW_RADIUS))
        glow = nextGlow

        val goal = target
        val current = pointer
        if (goal != null && current != null) {
            val dx = goal.x - current.x
            val dy = goal.y - current.y
            if (abs(dx) + abs(dy) > 0.8) {
                trail.addLast(current.copy(time = time))
                if (trail.size > 8) trail.removeFirst()
                pointer = Sample(current.x + dx * 0.52, current.y + dy * 0.52, goal.time)
            }
            if (time - goal.time >= POINTER_LIFETIME) {
                target = null
                pointer = null
            }
        }
        while (trail.firstOrNull()?.let { time - it.time >= TAIL_LIFETIME } == true) trail.removeFirst()
        while (taps.firstOrNull()?.let { time - it.time >= TAP_LIFETIME } == true) taps.removeFirst()

        var nextDamage = pointer?.let { damage(it.x, it.y, 20) }
        for (sample in trail) nextDamage = combine(nextDamage, damage(sample.x, sample.y, 7))
        for (tap in taps) nextDamage = combine(nextDamage, damage(tap.x, tap.y, 16))
        val dirty = nextDamage?.let { combine(pointerDamage, it) } ?: pointerDamage
        dirty?.let(::repaint)
        pointerDamage = nextDamage
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        if (width < 6 || height < 6) return
        val graphics = g.create() as Graphics2D
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            paintGlow(graphics)
            paintPointer(graphics)
            paintDock(graphics)
        } finally {
            graphics.dispose()
        }
    }

    private fun paintDock(g: Graphics2D) {
        if (dock.isEmpty) return
        for (spread in 5 downTo 1) {
            g.color = Color(14, 19, 35, 9)
            g.fillRoundRect(dock.x - spread, dock.y + 4 - spread, dock.width + spread * 2, dock.height + spread * 2, 22, 22)
        }
        g.color = Color(20, 23, 35, 249)
        g.fillRoundRect(dock.x, dock.y, dock.width, dock.height, 21, 21)
        g.color = Color(82, 88, 116)
        g.stroke = BasicStroke(1f)
        g.drawRoundRect(dock.x, dock.y, dock.width - 1, dock.height - 1, 21, 21)
        if (status.isVisible) {
            val centerY = dock.y + dock.height / 2
            g.color = Color(143, 153, 255, 45)
            g.fillOval(dock.x + 9, centerY - 6, 12, 12)
            g.color = Color(156, 166, 255)
            g.fillOval(dock.x + 12, centerY - 3, 6, 6)
            g.color = Color(78, 83, 107)
            g.drawLine(stop.x - 7, dock.y + 13, stop.x - 7, dock.y + dock.height - 13)
        }
    }

    private fun paintGlow(g: Graphics2D) {
        val border = RoundRectangle2D.Float(2.5f, 2.5f, width - 5f, height - 5f, 17f, 17f)
        g.color = Color(98, 112, 204, 100)
        g.stroke = BasicStroke(1f)
        g.draw(border)
        val light = glow ?: return
        g.paint = RadialGradientPaint(light, GLOW_RADIUS.toFloat(), GLOW_STOPS, GLOW_COLORS)
        g.stroke = BasicStroke(8f)
        g.draw(border)
        g.paint = RadialGradientPaint(light, GLOW_RADIUS.toFloat(), GLOW_STOPS, EDGE_COLORS)
        g.stroke = BasicStroke(2.5f)
        g.draw(border)
    }

    private fun paintPointer(g: Graphics2D) {
        for (tap in taps) {
            val phase = ((time - tap.time).toDouble() / TAP_LIFETIME).coerceIn(0.0, 1.0)
            val fade = 1.0 - phase
            val radius = 4.0 + 8.0 * (1.0 - fade * fade)
            g.color = Color(99, 110, 246, (fade * 180).roundToInt())
            g.stroke = BasicStroke(1.6f)
            g.draw(ellipse(tap, radius))
        }

        val current = pointer ?: return
        for (point in trail) {
            val opacity = (1.0 - (time - point.time).toDouble() / TAIL_LIFETIME).coerceIn(0.0, 1.0)
            circle(g, point, 0.8 + opacity, Color(127, 144, 244, (opacity * 120).roundToInt()))
        }
        val opacity = ((POINTER_LIFETIME - (time - current.time)) / 180.0).coerceIn(0.0, 1.0)
        val cursor = g.create() as Graphics2D
        try {
            cursor.translate(current.x, current.y)
            cursor.color = Color(93, 109, 248, (opacity * 250).roundToInt())
            cursor.fill(POINTER_SHAPE)
            cursor.color = Color(246, 249, 255, (opacity * 250).roundToInt())
            cursor.stroke = BasicStroke(1.25f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            cursor.draw(POINTER_SHAPE)
        } finally {
            cursor.dispose()
        }
    }

    private fun circle(g: Graphics2D, sample: Sample, radius: Double, color: Color) {
        g.color = color
        g.fill(ellipse(sample, radius))
    }

    private fun glowAt(time: Long): Point2D.Float {
        val w = (width - 5).coerceAtLeast(1)
        val h = (height - 5).coerceAtLeast(1)
        val distance = Math.floorMod(time, 3600L) / 3600f * (w + h) * 2
        val inset = 2.5f
        return when {
            distance < w -> Point2D.Float(inset + distance, inset)
            distance < w + h -> Point2D.Float(inset + w, inset + distance - w)
            distance < w * 2 + h -> Point2D.Float(inset + w * 2 + h - distance, inset + h)
            else -> Point2D.Float(inset, inset + (w + h) * 2 - distance)
        }
    }

    private companion object {
        const val GLOW_RADIUS = 125
        const val TAIL_LIFETIME = 160L
        const val POINTER_LIFETIME = 600L
        const val TAP_LIFETIME = 260L
        val GLOW_STOPS = floatArrayOf(0f, 0.38f, 1f)
        val GLOW_COLORS = arrayOf(Color(99, 122, 252, 104), Color(143, 93, 236, 50), Color(143, 93, 236, 0))
        val EDGE_COLORS = arrayOf(Color(192, 213, 255), Color(113, 117, 248, 233), Color(143, 93, 236, 0))
        val POINTER_SHAPE = Path2D.Double().apply {
            moveTo(0.0, 0.0)
            lineTo(1.8, 13.7)
            lineTo(5.2, 10.0)
            lineTo(10.1, 8.7)
            closePath()
        }

        fun now(): Long = System.nanoTime() / 1_000_000
        fun combine(a: Rectangle?, b: Rectangle): Rectangle = a?.union(b) ?: b
        fun damage(x: Double, y: Double, radius: Int) =
            Rectangle(x.roundToInt() - radius, y.roundToInt() - radius, radius * 2 + 1, radius * 2 + 1)
        fun ellipse(sample: Sample, radius: Double) =
            Ellipse2D.Double(sample.x - radius, sample.y - radius, radius * 2.0, radius * 2.0)
    }
}
