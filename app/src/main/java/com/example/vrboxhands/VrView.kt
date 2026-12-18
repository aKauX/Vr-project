package com.example.vrboxhands

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.View
import kotlin.math.hypot
import kotlin.math.max

class Win(var x: Float, var y: Float, val w: Float, val h: Float, val title: String, val tabs: List<String>) {
    var tab = 0
    fun barRect() = RectF(x + w * 0.25f, y + h + 4, x + w * 0.75f, y + h + 76)
    fun tabRect(k: Int): RectF {
        val tw = (w - 32) / tabs.size
        return RectF(x + 16 + k * tw, y + 14, x + 16 + (k + 1) * tw - 8, y + 70)
    }
}

class VrView(ctx: Context) : View(ctx) {
    @Volatile private var frame: Bitmap? = null
    @Volatile private var hands: List<FloatArray> = emptyList()
    @Volatile private var handsT = 0L

    private var scene: Bitmap? = null
    private var sc: Canvas? = null
    private var ew = 0
    private var eh = 0

    var ipd = 0f      // deslocamento do centro das lentes (px)
    var k = 0.22f     // força da correção de distorção
    var mode = 0      // 0 = volume ajusta lentes, 1 = ajusta distorção

    private val wins = mutableListOf<Win>()
    private var fw = 1f; private var fh = 1f; private var scale = 1f
    private var offX = 0f; private var offY = 0f

    private val cur = arrayOfNulls<FloatArray>(2)
    private val active = BooleanArray(2)
    private val pinching = BooleanArray(2)
    private val px = FloatArray(2); private val py = FloatArray(2)
    private val grab = arrayOfNulls<Win>(2)
    private val gox = FloatArray(2); private val goy = FloatArray(2)

    private val N = 16
    private val verts = FloatArray((N + 1) * (N + 1) * 2)

    private val bmpP = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    private val bones = intArrayOf(0,1,1,2,2,3,3,4,0,5,5,6,6,7,7,8,5,9,9,10,10,11,11,12,9,13,13,14,14,15,15,16,13,17,17,18,18,19,19,20,0,17)

    fun setFrame(b: Bitmap) { frame = b; postInvalidateOnAnimation() }
    fun setHands(h: List<FloatArray>) { hands = h; handsT = SystemClock.uptimeMillis() }
    fun toggleMode() { mode = 1 - mode }
    fun adjust(dir: Int) {
        if (mode == 0) ipd += dir * 6f else k = (k + dir * 0.03f).coerceIn(0f, 0.6f)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        ew = w / 2; eh = h
        scene = Bitmap.createBitmap(ew, eh, Bitmap.Config.ARGB_8888)
        sc = Canvas(scene!!)
        wins.clear()
        wins.add(Win(ew * 0.2f, eh * 0.12f, ew * 0.6f, eh * 0.46f, "main", listOf("Início", "Ajustes", "Sobre")))
        wins.add(Win(ew * 0.06f, eh * 0.68f, ew * 0.42f, eh * 0.18f, "notas", listOf("Nota 1", "Nota 2")))
    }

    private fun X(h: FloatArray, i: Int) = offX + h[2 * i] * fw * scale
    private fun Y(h: FloatArray, i: Int) = offY + h[2 * i + 1] * fh * scale

    override fun onDraw(canvas: Canvas) {
        val s = sc ?: return
        val sb = scene ?: return
        drawScene(s)
        canvas.drawColor(Color.BLACK)
        for (eye in 0..1) {
            val cx = if (eye == 0) ew / 2f + ipd else ew + ew / 2f - ipd
            buildMesh(cx, eh / 2f)
            canvas.save()
            canvas.clipRect(eye * ew.toFloat(), 0f, (eye + 1) * ew.toFloat(), eh.toFloat())
            canvas.drawBitmapMesh(sb, N, N, verts, 0, null, 0, null)
            canvas.restore()
        }
    }

    private fun buildMesh(cx: Float, cy: Float) {
        var idx = 0
        for (i in 0..N) {
            val ny = (i.toFloat() / N - 0.5f) * 2f
            for (j in 0..N) {
                val nx = (j.toFloat() / N - 0.5f) * 2f
                val f = 0.85f * (1f + k * (nx * nx + ny * ny))
                verts[idx++] = cx + nx * ew / 2f * f
                verts[idx++] = cy + ny * eh / 2f * f
            }
        }
    }

    private fun drawScene(c: Canvas) {
        c.drawColor(Color.rgb(15, 15, 18))
        val f = frame
        if (f != null) {
            fw = f.width.toFloat(); fh = f.height.toFloat()
            scale = max(ew / fw, eh / fh)
            offX = (ew - fw * scale) / 2f; offY = (eh - fh * scale) / 2f
            c.drawBitmap(f, null, RectF(offX, offY, offX + fw * scale, offY + fh * scale), bmpP)
        } else {
            text.textSize = 40f; text.textAlign = Paint.Align.CENTER
            c.drawText("Iniciando câmera...", ew / 2f, eh / 2f, text)
        }
        updateInteraction()
        for (w in wins) drawWin(c, w)
        drawHands(c)
        text.textSize = 26f; text.textAlign = Paint.Align.CENTER; text.alpha = 160
        c.drawText(if (mode == 0) "Volume: distância das lentes" else "Volume: distorção", ew / 2f, eh - 24f, text)
        text.alpha = 255
    }

    private fun updateInteraction() {
        val hs = if (SystemClock.uptimeMillis() - handsT < 300) hands.sortedBy { it[0] } else emptyList()
        for (i in 0..1) {
            if (i >= hs.size) { active[i] = false; pinching[i] = false; grab[i] = null; cur[i] = null; continue }
            val h = hs[i]; cur[i] = h
            val was0 = active[i]
            active[i] = true
            val palm = hypot(X(h, 0) - X(h, 9), Y(h, 0) - Y(h, 9)).coerceAtLeast(1f)
            val d = hypot(X(h, 4) - X(h, 8), Y(h, 4) - Y(h, 8)) / palm
            val nx = (X(h, 4) + X(h, 8)) / 2f; val ny = (Y(h, 4) + Y(h, 8)) / 2f
            if (!was0) { px[i] = nx; py[i] = ny } else { px[i] += (nx - px[i]) * 0.5f; py[i] += (ny - py[i]) * 0.5f }
            val was = pinching[i]
            pinching[i] = if (was) d < 0.45f else d < 0.28f
            if (pinching[i] && !was) onPinchStart(i)
            if (!pinching[i]) grab[i] = null
            grab[i]?.let {
                it.x = (px[i] - gox[i]).coerceIn(0f, ew - it.w)
                it.y = (py[i] - goy[i]).coerceIn(0f, eh - it.h - 90f)
            }
        }
    }

    private fun onPinchStart(i: Int) {
        for (w in wins.reversed()) {
            if (w.barRect().contains(px[i], py[i])) {
                grab[i] = w; gox[i] = px[i] - w.x; goy[i] = py[i] - w.y
                wins.remove(w); wins.add(w); return
            }
            for (t in w.tabs.indices) if (w.tabRect(t).contains(px[i], py[i])) {
                w.tab = t; wins.remove(w); wins.add(w); return
            }
        }
    }

    private fun hover(r: RectF): Boolean {
        for (i in 0..1) if (active[i] && r.contains(px[i], py[i])) return true
        return false
    }

    private fun content(w: Win): List<String> = when ("${w.title}/${w.tab}") {
        "main/0" -> listOf("Olá!", "Pince (polegar + indicador)", "para tocar nas abas e", "segure a barra de baixo", "para mover a janela.")
        "main/1" -> listOf("Distância das lentes: ${ipd.toInt()}", "Distorção: ${"%.2f".format(k)}", "Volume +/- ajusta.", "Toque na tela para trocar", "o que o volume ajusta.")
        "main/2" -> listOf("VR Hands", "Câmera traseira + MediaPipe", "Rastreio de 2 mãos")
        "notas/0" -> listOf("Ideias aqui")
        else -> listOf("Segunda nota")
    }

    private fun drawWin(c: Canvas, w: Win) {
        fill.color = Color.argb(225, 28, 28, 34)
        c.drawRoundRect(RectF(w.x, w.y, w.x + w.w, w.y + w.h), 36f, 36f, fill)
        text.textAlign = Paint.Align.CENTER; text.textSize = 30f
        for (t in w.tabs.indices) {
            val r = w.tabRect(t)
            fill.color = if (t == w.tab) Color.argb(255, 70, 70, 90) else if (hover(r)) Color.argb(200, 55, 55, 70) else Color.argb(120, 45, 45, 55)
            c.drawRoundRect(r, 28f, 28f, fill)
            c.drawText(w.tabs[t], r.centerX(), r.centerY() + 11f, text)
        }
        text.textAlign = Paint.Align.LEFT; text.textSize = 32f
        var y = w.y + 130f
        for (line in content(w)) { c.drawText(line, w.x + 28f, y, text); y += 44f }
        val bar = w.barRect()
        val held = grab[0] === w || grab[1] === w
        fill.color = Color.argb(if (held) 255 else if (hover(bar)) 230 else 150, 255, 255, 255)
        val bb = RectF(bar.left + 40, bar.centerY() - 8, bar.right - 40, bar.centerY() + 8)
        if (held || hover(bar)) bb.inset(-30f, -4f)
        c.drawRoundRect(bb, 12f, 12f, fill)
    }

    private fun drawHands(c: Canvas) {
        for (i in 0..1) {
            val h = cur[i] ?: continue
            stroke.color = Color.argb(150, 255, 255, 255); stroke.strokeWidth = 4f
            var b = 0
            while (b < bones.size) { c.drawLine(X(h, bones[b]), Y(h, bones[b]), X(h, bones[b + 1]), Y(h, bones[b + 1]), stroke); b += 2 }
            fill.color = Color.argb(200, 255, 255, 255)
            for (p in 0 until 21) c.drawCircle(X(h, p), Y(h, p), 6f, fill)
            if (pinching[i]) {
                fill.color = Color.WHITE
                c.drawCircle(px[i], py[i], 15f, fill)
            } else {
                stroke.color = Color.WHITE; stroke.strokeWidth = 5f
                c.drawCircle(px[i], py[i], 28f, stroke)
            }
        }
    }
}
