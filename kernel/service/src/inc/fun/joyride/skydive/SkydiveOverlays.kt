package inc.`fun`.joyride.skydive

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.view.WindowManager.LayoutParams.*
import android.widget.*
import inc.`fun`.joyride.R
import org.json.JSONObject
import kotlin.math.roundToInt

/** The cursor, ink and messages never intercept user touches. */
internal class SkydiveOverlays(
    private val ax: SkydiveWindows,
    announcementMs: Long,
    /** fix2: tapping the overlay's Stop chip ends the session. */
    private val onStopRequested: (() -> Unit)? = null,
) : AutoCloseable {
    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private fun dp(v: Int) = (v * ax.resources.displayMetrics.density).roundToInt()
    private fun layout(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(w, h, TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or flags, PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    private val topInset = wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
    private val banner = SkydiveAnnouncement(ax, announcementMs)
    private val ink = SkydiveInk(ax)
    private val pointer = SkydivePointer(ax)
    // Local-mode stage line (fix1): a small pill under the announcement
    // banner, so the session's stage is visible on screen, not only in
    // logcat. Blank text hides it; the cloud flow never sets it.
    private val status = TextView(ax).apply {
        background = GradientDrawable().apply {
            setColor(0xd9101014.toInt())
            cornerRadius = dp(14).toFloat()
            setStroke(maxOf(1, dp(1) - 1), 0x55ffffff)
        }
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(Color.WHITE)
        includeFontPadding = false
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        maxWidth = dp(300)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        visibility = View.GONE
    }
    private val header = LinearLayout(ax).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        addView(banner, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(status, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
            .apply { topMargin = dp(6) })
    }
    private val layer = FrameLayout(ax).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(ink, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
        addView(header, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { setMargins(dp(16), topInset + dp(8), dp(16), dp(48)) })
    }

    // fix2: a tappable Stop chip in its OWN touchable window (the main
    // layer is FLAG_NOT_TOUCHABLE by design). Visible exactly while a
    // local stage line is showing, i.e. while a session runs.
    private val stopChip = TextView(ax).apply {
        background = GradientDrawable().apply {
            setColor(0xd9a4261f.toInt())
            cornerRadius = dp(14).toFloat()
            setStroke(maxOf(1, dp(1) - 1), 0x55ffffff)
        }
        text = "Stop"
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(Color.WHITE)
        includeFontPadding = false
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(5), dp(12), dp(5))
        visibility = View.GONE
        setOnClickListener { onStopRequested?.invoke() }
    }
    private var stopAdded = false

    /** Show the local loop's current stage next to the session visuals. */
    fun setStatus(text: String) {
        if (text.isBlank()) {
            status.visibility = View.GONE
            stopChip.visibility = View.GONE
        } else {
            status.text = text
            status.visibility = View.VISIBLE
            if (onStopRequested != null) showStopChip()
        }
    }

    private fun showStopChip() {
        if (!stopAdded) {
            val params = layout(WRAP_CONTENT, WRAP_CONTENT, 0).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(16)
                y = topInset + dp(56)
            }
            runCatching { wm.addView(stopChip, params) }
            stopAdded = true
        }
        stopChip.visibility = View.VISIBLE
    }
    init {
        pointer.connecting()
        wm.addView(layer, layout(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE or FLAG_KEEP_SCREEN_ON))
    }

    fun connected(voice: Boolean) {
        if (voice) pointer.greet() else pointer.finishConnecting()
    }

    fun dismissGreeting() = pointer.dismissGreeting()

    fun announce(value: String) = banner.show(value).also { if (it) pointer.dismissGreeting() }

    fun draw(params: JSONObject, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (params.optBoolean("clear")) {
            ink.clear()
            banner.dismiss()
            return true
        }
        return ink.add(params, width, height).also { if (it) pointer.dismissGreeting() }
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 100) {
        pointer.point(x, y, press, travelMs)
    }

    fun targetChanged(available: Boolean) {
        ink.clear()
        pointer.targetChanged(available)
        banner.dismiss()
    }

    fun showEndPill(message: String): Boolean {
        if (SkydiveWindows.instance !== ax || layer.parent == null ||
            ax.getSystemService(android.app.KeyguardManager::class.java)!!.isKeyguardLocked ||
            !ax.getSystemService(android.os.PowerManager::class.java)!!.isInteractive) return false
        close()
        val icon = ax.getDrawable(R.drawable.cursor)!!.apply { setBounds(0, 0, dp(18), dp(18)) }
        val notice = TextView(ax).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            background = GradientDrawable().apply {
                setColor(0xff101014.toInt())
                cornerRadius = dp(32).toFloat()
                setStroke(maxOf(1, dp(1) - 1), 0x55ffffff)
            }
            text = message
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setCompoundDrawables(icon, null, null, null)
            compoundDrawablePadding = dp(7)
            setPadding(dp(17), dp(8), dp(17), dp(8))
            minimumHeight = dp(36)
        }
        wm.addView(notice, layout(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCHABLE).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topInset + dp(6)
            title = "Joyride session end"
        })
        ax.keepEndPill(notice, 5_000L)
        return true
    }

    override fun close() {
        targetChanged(false)
        if (stopAdded && stopChip.parent != null) {
            runCatching { wm.removeViewImmediate(stopChip) }
        }
        stopAdded = false
        if (layer.parent != null) wm.removeViewImmediate(layer)
    }
}
