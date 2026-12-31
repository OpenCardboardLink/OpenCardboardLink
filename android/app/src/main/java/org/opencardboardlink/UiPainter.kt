package org.opencardboardlink

import android.content.Context
import android.graphics.*
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils

const val PANEL_WIDTH = 1280
const val WINDOW_HEIGHT = 800
const val DOCK_HEIGHT = 260

private val PANEL = Color.argb(240, 28, 30, 35)
private val CARD = Color.rgb(45, 48, 56)
private val CARD_HOVER = Color.rgb(68, 73, 86)
private val ACCENT = Color.rgb(45, 136, 255)
private val MUTED = Color.rgb(170, 174, 184)
private val AMBER = Color.rgb(255, 184, 77)
private val RED = Color.rgb(255, 112, 102)

/** What the main window shows. */
class WindowSpec(
    val title: String, val subtitle: String, val tiles: List<Tile>,
    val heroIcon: Int = 0, val heroText: String = "", val pages: Int = 1, val page: Int = 0,
    val heroImage: Drawable? = null, // in place of the icon
)

/** Draws the menu panels into bitmaps, which the renderer shows in the world. */
class UiPainter(private val context: Context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val icons = HashMap<Int, Drawable>()

    fun window(spec: WindowSpec, hover: Tile?, appIcon: (Tile) -> Drawable?): Bitmap {
        val bitmap = Bitmap.createBitmap(PANEL_WIDTH, WINDOW_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        box(canvas, 0f, 0f, PANEL_WIDTH.toFloat(), WINDOW_HEIGHT.toFloat(), 44f, PANEL)
        write(canvas, spec.title, 56f, 84f, 50f, Color.WHITE, Paint.Align.LEFT, bold = true, maxWidth = 640f)
        write(canvas, spec.subtitle, PANEL_WIDTH - 56f, 80f, 28f, MUTED, Paint.Align.RIGHT, maxWidth = 500f)
        paint.color = Color.argb(30, 255, 255, 255)
        canvas.drawRect(40f, 116f, PANEL_WIDTH - 40f, 118f, paint)
        if (spec.heroImage != null) {
            spec.heroImage.setBounds(PANEL_WIDTH / 2 - 100, 170, PANEL_WIDTH / 2 + 100, 370)
            spec.heroImage.draw(canvas)
        } else if (spec.heroIcon != 0) icon(canvas, spec.heroIcon, PANEL_WIDTH / 2f, 270f, 170f, ACCENT)
        if (spec.heroText.isNotEmpty()) spec.heroText.lines().forEachIndexed { i, line ->
            write(canvas, line, PANEL_WIDTH / 2f, 450f + i * 54f, 38f, Color.WHITE, Paint.Align.CENTER, maxWidth = 1160f)
        }
        for (tile in spec.tiles) draw(canvas, tile, tile === hover, appIcon)
        if (spec.pages > 1) {
            val gap = 30f
            val left = PANEL_WIDTH / 2f - gap * (spec.pages - 1) / 2
            for (i in 0 until spec.pages) {
                paint.color = if (i == spec.page) Color.WHITE else Color.argb(80, 255, 255, 255)
                canvas.drawCircle(left + i * gap, WINDOW_HEIGHT - 30f, 7f, paint)
            }
        }
        return bitmap
    }

    /** The bar above an app window. */
    fun title(label: String, buttons: List<Tile>, focused: Boolean, hover: Tile?): Bitmap {
        val bitmap = Bitmap.createBitmap(TITLE_WIDTH, TITLE_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        box(canvas, 0f, 0f, TITLE_WIDTH.toFloat(), TITLE_HEIGHT.toFloat(), 26f, if (focused) ACCENT else PANEL)
        write(canvas, label, 28f, 47f, 34f, Color.WHITE, Paint.Align.LEFT, maxWidth = buttons.minOf { it.x } - 40f)
        for (button in buttons) {
            if (button === hover) box(canvas, button.x, button.y, button.w, button.h, 26f, CARD_HOVER)
            else if (button.active) box(canvas, button.x, button.y, button.w, button.h, 26f, Color.argb(90, 255, 255, 255))
            icon(canvas, button.icon, button.x + button.w / 2, button.y + button.h / 2, 44f, Color.WHITE)
        }
        return bitmap
    }

    fun dock(tiles: List<Tile>, hover: Tile?, time: String, status: StatusLine, toast: String): Bitmap {
        val bitmap = Bitmap.createBitmap(PANEL_WIDTH, DOCK_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        toast(canvas, toast)
        box(canvas, 0f, 70f, PANEL_WIDTH.toFloat(), DOCK_HEIGHT - 70f, 60f, PANEL)
        val up = if (status.problem.isEmpty()) 0f else 24f // makes room for a third line
        write(canvas, time, 130f, 165f - up, 48f, Color.WHITE, Paint.Align.CENTER, bold = true)
        write(canvas, status.battery, 130f, 210f - up, 28f, color(status.batteryConcern), Paint.Align.CENTER, maxWidth = 200f)
        if (status.problem.isNotEmpty())
            write(canvas, status.problem, 130f, 226f, 28f, color(status.problemConcern), Paint.Align.CENTER, maxWidth = 200f)
        for (tile in tiles) draw(canvas, tile, tile === hover) { null }
        return bitmap
    }

    private fun color(concern: Concern) = when (concern) { Concern.NONE -> MUTED; Concern.WARN -> AMBER; Concern.ALERT -> RED }

    /** The keyboard, with messages above it as on the bottom bar it replaces. */
    fun keyboard(keys: List<Tile>, hover: Tile?, toast: String): Bitmap {
        val bitmap = Bitmap.createBitmap(PANEL_WIDTH, KEYBOARD_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        toast(canvas, toast)
        box(canvas, 0f, 70f, PANEL_WIDTH.toFloat(), KEYBOARD_HEIGHT - 70f, 40f, PANEL)
        for (key in keys) draw(canvas, key, key === hover) { null }
        return bitmap
    }

    /** A popup or notification, which stands on the bottom edge of its panel. The rest is transparent. */
    fun popup(title: String, layout: PopupLayout, hover: Tile?): Bitmap {
        val bitmap = Bitmap.createBitmap(POPUP_WIDTH, POPUP_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        box(canvas, 0f, layout.top, POPUP_WIDTH.toFloat(), POPUP_HEIGHT - layout.top, 40f, PANEL)
        write(canvas, title, 36f, layout.top + 56f, 38f, Color.WHITE, Paint.Align.LEFT, bold = true, maxWidth = POPUP_WIDTH - 150f)
        layout.lines.forEachIndexed { i, line ->
            write(canvas, line, 36f, layout.top + POPUP_TITLE + 32f + i * POPUP_LINE, 34f, Color.WHITE, Paint.Align.LEFT,
                maxWidth = POPUP_WIDTH - 72f)
        }
        for (tile in layout.tiles) draw(canvas, tile, tile === hover) { null }
        return bitmap
    }

    private fun toast(canvas: Canvas, message: String) {
        if (message.isEmpty()) return
        text.textSize = 30f
        val half = (text.measureText(message).coerceAtMost(1100f) + 60f) / 2
        box(canvas, PANEL_WIDTH / 2f - half, 0f, half * 2, 56f, 28f, PANEL)
        write(canvas, message, PANEL_WIDTH / 2f, 39f, 30f, Color.WHITE, Paint.Align.CENTER, maxWidth = 1100f)
    }

    private fun draw(canvas: Canvas, tile: Tile, hover: Boolean, appIcon: (Tile) -> Drawable?) {
        val cx = tile.x + tile.w / 2
        val cy = tile.y + tile.h / 2
        canvas.save()
        if (hover) canvas.scale(1.06f, 1.06f, cx, cy)
        when (tile.kind) {
            Tile.Kind.DOCK -> {
                val r = 48f
                paint.color = if (tile.active) ACCENT else if (hover) CARD_HOVER else CARD
                canvas.drawCircle(cx, tile.y + 62f, r, paint)
                if (hover) ring(canvas) { canvas.drawCircle(cx, tile.y + 62f, r, it) }
                icon(canvas, tile.icon, cx, tile.y + 62f, 54f, Color.WHITE)
                write(canvas, tile.label, cx, tile.y + 148f, 26f, if (hover) Color.WHITE else MUTED, Paint.Align.CENTER)
            }
            Tile.Kind.APP -> {
                if (hover) card(canvas, tile, true)
                appIcon(tile)?.let {
                    it.setBounds((cx - 55).toInt(), (tile.y + 16).toInt(), (cx + 55).toInt(), (tile.y + 126).toInt())
                    it.draw(canvas)
                }
                if (tile.active) { // opens in VR
                    box(canvas, cx + 22, tile.y + 92, 66f, 40f, 20f, ACCENT)
                    write(canvas, "VR", cx + 55, tile.y + 122, 28f, Color.WHITE, Paint.Align.CENTER, bold = true)
                }
                badge(canvas, tile, cx)
                write(canvas, tile.label, cx, tile.y + 166f, 26f, Color.WHITE, Paint.Align.CENTER, maxWidth = tile.w - 16)
            }
            Tile.Kind.FILE -> {
                if (hover) card(canvas, tile, true)
                val preview = appIcon(tile) // not kept here: there can be thousands of photos
                if (preview == null) icon(canvas, tile.icon, cx, tile.y + 71f, 96f, if (tile.active) ACCENT else Color.WHITE)
                else {
                    val scale = minOf(160f / preview.intrinsicWidth, 118f / preview.intrinsicHeight)
                    val w = preview.intrinsicWidth * scale / 2
                    val h = preview.intrinsicHeight * scale / 2
                    preview.setBounds((cx - w).toInt(), (tile.y + 71 - h).toInt(), (cx + w).toInt(), (tile.y + 71 + h).toInt())
                    preview.draw(canvas)
                }
                badge(canvas, tile, cx)
                write(canvas, tile.label, cx, tile.y + 166f, 26f, Color.WHITE, Paint.Align.CENTER, maxWidth = tile.w - 16)
            }
            Tile.Kind.CARD -> {
                card(canvas, tile, hover)
                icon(canvas, tile.icon, cx, cy - 30, 96f, if (tile.active) ACCENT else Color.WHITE)
                write(canvas, tile.label, cx, tile.y + tile.h - 36, 32f, Color.WHITE, Paint.Align.CENTER, maxWidth = tile.w - 24)
            }
            Tile.Kind.ARROW -> {
                card(canvas, tile, hover)
                icon(canvas, tile.icon, cx, cy, 48f, Color.WHITE)
            }
            Tile.Kind.SLIDER -> {
                card(canvas, tile, hover)
                val percent = Math.round(tile.value * 100)
                write(canvas, tile.label, tile.trackX, tile.y + 54f, 32f, Color.WHITE, Paint.Align.LEFT)
                val value = tile.detail.ifEmpty { if (percent == 0) "Off" else "$percent%" }
                write(canvas, value, tile.trackX + tile.trackWidth, tile.y + 54f, 32f, if (value == "Off") MUTED else Color.WHITE, Paint.Align.RIGHT)
                val y = tile.y + tile.h - 42f
                val knob = tile.trackX + tile.value * tile.trackWidth
                box(canvas, tile.trackX, y - 6f, tile.trackWidth, 12f, 6f, MUTED)
                box(canvas, tile.trackX, y - 6f, knob - tile.trackX, 12f, 6f, ACCENT)
                paint.color = Color.WHITE
                canvas.drawCircle(knob, y, if (hover) 22f else 18f, paint)
            }
            Tile.Kind.KEY -> {
                box(canvas, tile.x, tile.y, tile.w, tile.h, 14f, if (hover || tile.active) ACCENT else CARD)
                write(canvas, tile.label, cx, cy + 13, if (tile.label.length == 1) 42f else 32f, Color.WHITE, Paint.Align.CENTER)
            }
            Tile.Kind.ROW -> {
                card(canvas, tile, hover)
                val icon = appIcon(tile) // not kept here: rows come and go
                icon?.let {
                    it.setBounds((tile.x + 22).toInt(), (cy - 36).toInt(), (tile.x + 94).toInt(), (cy + 36).toInt())
                    it.draw(canvas)
                }
                write(canvas, tile.label, tile.x + 118, tile.y + 52, 32f, Color.WHITE, Paint.Align.LEFT, bold = true, maxWidth = tile.w - 146)
                write(canvas, tile.detail, tile.x + 118, tile.y + 96, 28f, MUTED, Paint.Align.LEFT, maxWidth = tile.w - 146)
            }
            Tile.Kind.BUTTON -> {
                box(canvas, tile.x, tile.y, tile.w, tile.h, tile.h / 2, if (hover) ACCENT else CARD)
                if (tile.active) ring(canvas) {
                    canvas.drawRoundRect(RectF(tile.x, tile.y, tile.x + tile.w, tile.y + tile.h), tile.h / 2, tile.h / 2, it)
                }
                write(canvas, tile.label, cx, cy + 11, 32f, Color.WHITE, Paint.Align.CENTER, maxWidth = tile.w - 32)
            }
        }
        canvas.restore()
    }

    private fun badge(canvas: Canvas, tile: Tile, cx: Float) {
        if (tile.badge == 0) return
        paint.color = PANEL
        canvas.drawCircle(cx - 55, tile.y + 34, 26f, paint)
        icon(canvas, tile.badge, cx - 55, tile.y + 34, 38f, Color.WHITE)
    }

    private fun card(canvas: Canvas, tile: Tile, hover: Boolean) {
        box(canvas, tile.x, tile.y, tile.w, tile.h, 30f, if (hover) CARD_HOVER else CARD)
        if (hover) ring(canvas) { canvas.drawRoundRect(RectF(tile.x, tile.y, tile.x + tile.w, tile.y + tile.h), 30f, 30f, it) }
    }

    private fun ring(canvas: Canvas, shape: (Paint) -> Unit) {
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5f; color = ACCENT }
        shape(stroke)
    }

    private fun box(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, radius: Float, color: Int) {
        paint.color = color
        canvas.drawRoundRect(RectF(x, y, x + w, y + h), radius, radius, paint)
    }

    private fun icon(canvas: Canvas, id: Int, cx: Float, cy: Float, size: Float, color: Int) {
        val drawable = icons.getOrPut(id) { context.getDrawable(id)!!.mutate() }
        drawable.setTint(color)
        val half = size / 2
        drawable.setBounds((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
        drawable.draw(canvas)
    }

    private fun write(canvas: Canvas, value: String, x: Float, y: Float, size: Float, color: Int, align: Paint.Align,
                      bold: Boolean = false, maxWidth: Float = 0f) {
        text.textSize = size
        text.color = color
        text.textAlign = align
        text.typeface = Typeface.create("sans-serif-medium", if (bold) Typeface.BOLD else Typeface.NORMAL)
        val shown = if (maxWidth > 0) TextUtils.ellipsize(value, text, maxWidth, TextUtils.TruncateAt.END) else value
        canvas.drawText(shown.toString(), x, y, text)
    }
}
