package com.example.vrboxhands

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import kotlin.math.*

const val WW = 1000f
const val WH = 560f

// Resolução interna de renderização de cada WebView (horizontal, mesma proporção da área de conteúdo
// da janela: 976 x 468). É reduzida para caber inteira na janela.
const val CW = 1600
const val CH = 768

private const val DESKTOP_UA =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

// 0..1 = mãos pela câmera, 2..3 = Joy-Con esquerdo/direito
private const val SLOTS = 4
private const val JOY_DIST = 2.2f      // distância (m) da esfera onde ficam as janelas, para o raio do controle
private const val SCROLL_RATE = 16f    // "cliques de roda" por segundo no analógico cheio

class Site(val name: String, val url: String, val color: Int)

class Win(val type: Int, val title: String, var yaw: Float, var pitch: Float) {
    var sx = 0f; var sy = 0f; var k = 1f; var ang = 0f; var vis = false
    var web: WebView? = null; var bmp: Bitmap? = null; var cap = 0L
    var desktop = true
}

class VrView(ctx: Context) : View(ctx) {
    var host: FrameLayout? = null
    @Volatile private var frame: Bitmap? = null
    @Volatile private var hands: List<FloatArray> = emptyList()
    @Volatile private var handsT = 0L

    private var scene: Bitmap? = null
    private var sc: Canvas? = null
    private var ew = 0
    private var eh = 0
    var ipd = 0f
    var k = 0.22f
    var mode = 0

    // orientação da cabeça: matriz dispositivo->mundo (padrão: olhando para o norte, em pé)
    private val R = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)
    private var haveRot = false
    private val wins = mutableListOf<Win>()

    private val mobileUA: String by lazy { WebSettings.getDefaultUserAgent(context) }

    // Joy-Cons: índice 0 = esquerdo, 1 = direito
    val joy = arrayOfNulls<JoyCon>(2)
    private val joyHover = arrayOfNulls<Win>(2)
    private var hudMsg = ""
    private var hudUntil = 0L
    private var lastInt = 0L
    private var tx = 0f
    private var ty = 0f

    private val sites = listOf(
        Site("YouTube", "https://m.youtube.com", 0xFFE53935.toInt()),
        Site("Twitch", "https://www.twitch.tv", 0xFF8E44AD.toInt()),
        Site("Steam", "https://store.steampowered.com", 0xFF2A475E.toInt()),
        Site("Google", "https://www.google.com", 0xFF4285F4.toInt()),
        Site("Spotify", "https://open.spotify.com", 0xFF1DB954.toInt()),
        Site("Netflix", "https://www.netflix.com", 0xFFB71C1C.toInt()),
        Site("Reddit", "https://www.reddit.com", 0xFFFF5700.toInt()),
        Site("Wikipedia", "https://pt.wikipedia.org", 0xFF607D8B.toInt()),
        Site("Discord", "https://discord.com/app", 0xFF5865F2.toInt()),
        Site("GitHub", "https://github.com", 0xFF24292F.toInt()),
        Site("ChatGPT", "https://chatgpt.com", 0xFF10A37F.toInt()),
        Site("Amazon", "https://www.amazon.com.br", 0xFFFF9900.toInt())
    )

    private val content = RectF(-WW / 2 + 12, -WH / 2 + 80, WW / 2 - 12, WH / 2 - 12)
    private val bar = RectF(-180f, WH / 2 + 8, 180f, WH / 2 + 76)
    private val header = RectF(-WW / 2, -WH / 2, WW / 2 - 90, -WH / 2 + 78)
    private val panel = RectF(-WW / 2, -WH / 2, WW / 2, WH / 2)
    private val closeX = WW / 2 - 45
    private val closeY = -WH / 2 + 39
    private val closeR = 28f

    // botões do cabeçalho das janelas de app: 0 = PC/Cel, 1 = zoom -, 2 = zoom +, 3 = voltar
    private val btnR = 24f
    private fun btn(n: Int): RectF {
        val cx = closeX - 72f - n * 62f
        return RectF(cx - btnR, closeY - btnR, cx + btnR, closeY + btnR)
    }

    private var fw = 1f; private var fh = 1f; private var scale = 1f
    private var offX = 0f; private var offY = 0f

    private val cur = arrayOfNulls<FloatArray>(2)
    private val active = BooleanArray(SLOTS)
    private val pinching = BooleanArray(SLOTS)
    private val px = FloatArray(SLOTS); private val py = FloatArray(SLOTS)
    private val grab = arrayOfNulls<Win>(SLOTS)
    private val touchWin = arrayOfNulls<Win>(SLOTS)
    private val downT = LongArray(SLOTS)
    private val gox = FloatArray(SLOTS); private val goy = FloatArray(SLOTS)
    private var lxv = 0f; private var lyv = 0f
    private var uy = 0f; private var up = 0f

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
    fun adjust(dir: Int) { if (mode == 0) ipd += dir * 6f else k = (k + dir * 0.03f).coerceIn(0f, 0.6f) }

    fun setRot(m: FloatArray) {
        System.arraycopy(m, 0, R, 0, 9)
        if (!haveRot) { haveRot = true; openLauncher() }
        val hy = headYaw()
        for (j in joy) j?.headYaw = hy
        postInvalidateOnAnimation()
    }

    // ---------- Joy-Con ----------
    fun setJoy(hand: Int, jc: JoyCon?) {
        joy[hand] = jc
        jc?.headYaw = headYaw()
        showMsg(if (jc != null) "${if (hand == 0) "Joy-Con L" else "Joy-Con R"} conectado" else "")
        postInvalidateOnAnimation()
    }

    fun clearJoy(jc: JoyCon) {
        for (h in 0..1) if (joy[h] === jc) joy[h] = null
        showMsg("Joy-Con desconectado")
    }

    fun showMsg(s: String) {
        hudMsg = s
        hudUntil = SystemClock.uptimeMillis() + 3500
    }

    private fun recenterControllers() {
        val hy = headYaw()
        for (j in joy) j?.recenterYaw(hy)
    }

    private fun calibrateJoy() {
        var n = 0
        for (j in joy) if (j != null) { j.startCalibration(); if (j.hasImu) n++ }
        if (n == 0) {
            showMsg(
                if (joy.all { it == null }) "Nenhum Joy-Con detectado (pareie pelo Bluetooth do Android)"
                else "Este Joy-Con não expõe sensores (IMU) ao Android"
            )
        }
    }

    fun joyCommand(cmd: Int, hand: Int) {
        when (cmd) {
            CMD_LAUNCHER -> openLauncher()
            CMD_RECENTER -> { recenterControllers(); showMsg("Controles recentralizados") }
            else -> {
                val w = joyHover[hand]?.takeIf { it.type == 1 } ?: wins.lastOrNull { it.type == 1 } ?: return
                when (cmd) {
                    CMD_BACK -> onHeaderButton(w, 3)
                    CMD_ZOOM_IN -> onHeaderButton(w, 2)
                    CMD_ZOOM_OUT -> onHeaderButton(w, 1)
                    CMD_VIEW -> onHeaderButton(w, 0)
                }
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        ew = w / 2; eh = h
        scene = Bitmap.createBitmap(ew, eh, Bitmap.Config.ARGB_8888)
        sc = Canvas(scene!!)
    }

    // ---------- câmera / projeção ----------
    private fun headYaw() = atan2(-R[2], -R[5])
    private fun headPitch() = asin((-R[8]).coerceIn(-1f, 1f))
    private fun focal() = ew / 2f

    private fun project(w: Win) {
        val dx = cos(w.pitch) * sin(w.yaw); val dy = cos(w.pitch) * cos(w.yaw); val dz = sin(w.pitch)
        val cx = dx * R[0] + dy * R[3] + dz * R[6]
        val cy = dx * R[1] + dy * R[4] + dz * R[7]
        val cz = -(dx * R[2] + dy * R[5] + dz * R[8])
        w.vis = cz > 0.3f
        if (!w.vis) return
        w.sx = ew / 2f + cx / cz * focal()
        w.sy = eh / 2f - cy / cz * focal()
        w.k = 0.65f / cz
        w.ang = Math.toDegrees(atan2(R[6], R[7]).toDouble()).toFloat()
    }

    // projeta uma direção (yaw/pitch no mundo) para a tela de um olho; resultado em tx/ty
    private fun projDir(yaw: Float, pitch: Float): Boolean {
        val dx = cos(pitch) * sin(yaw); val dy = cos(pitch) * cos(yaw); val dz = sin(pitch)
        val cx = dx * R[0] + dy * R[3] + dz * R[6]
        val cy = dx * R[1] + dy * R[4] + dz * R[7]
        val cz = -(dx * R[2] + dy * R[5] + dz * R[8])
        if (cz <= 0.15f) return false
        tx = ew / 2f + cx / cz * focal()
        ty = eh / 2f - cy / cz * focal()
        return true
    }

    private fun unproject(x: Float, y: Float) {
        val a = (x - ew / 2f) / focal(); val b = -(y - eh / 2f) / focal()
        val n = sqrt(a * a + b * b + 1f)
        val cx = a / n; val cy = b / n; val cz = 1f / n
        val dx = R[0] * cx + R[1] * cy - R[2] * cz
        val dy = R[3] * cx + R[4] * cy - R[5] * cz
        val dz = R[6] * cx + R[7] * cy - R[8] * cz
        uy = atan2(dx, dy); up = asin(dz.coerceIn(-1f, 1f))
    }

    private fun toLocal(w: Win, x: Float, y: Float) {
        val th = Math.toRadians(w.ang.toDouble()); val c = cos(th).toFloat(); val s = sin(th).toFloat()
        val dx = x - w.sx; val dy = y - w.sy
        lxv = (dx * c + dy * s) / w.k; lyv = (-dx * s + dy * c) / w.k
    }

    // ---------- janelas ----------
    private fun front(w: Win) { wins.remove(w); wins.add(w) }

    // Modo "PC" (padrão): user-agent de desktop + viewport largo, a página inteira aparece
    // ajustada à janela. Modo "Cel": layout mobile do site.
    private fun applyViewMode(wv: WebView, desktop: Boolean) {
        val st = wv.settings
        st.userAgentString = if (desktop) DESKTOP_UA else mobileUA
        st.useWideViewPort = desktop
        st.loadWithOverviewMode = desktop
    }

    private fun spawn(type: Int, title: String, url: String?): Win {
        val w = Win(type, title, headYaw(), headPitch() - 0.05f)
        val h = host
        if (url != null && h != null) {
            val wv = WebView(context)
            wv.settings.javaScriptEnabled = true
            wv.settings.domStorageEnabled = true
            wv.settings.mediaPlaybackRequiresUserGesture = false
            wv.settings.setSupportZoom(true)
            wv.settings.builtInZoomControls = true
            wv.settings.displayZoomControls = false
            applyViewMode(wv, w.desktop)
            wv.webViewClient = WebViewClient()
            wv.loadUrl(url)
            h.addView(wv, 0, FrameLayout.LayoutParams(CW, CH))
            w.web = wv
            w.bmp = Bitmap.createBitmap(CW, CH, Bitmap.Config.ARGB_8888)
        }
        wins.add(w)
        return w
    }

    private fun openLauncher() {
        val l = wins.firstOrNull { it.type == 0 }
        if (l == null) spawn(0, "Software", null)
        else { l.yaw = headYaw(); l.pitch = headPitch() - 0.05f; front(l) }
    }

    private fun closeWin(w: Win) {
        wins.remove(w)
        w.web?.let { host?.removeView(it); it.destroy() }
        w.bmp = null
        for (i in 0 until SLOTS) {
            if (grab[i] === w) grab[i] = null
            if (touchWin[i] === w) {
                touchWin[i] = null
                pinching[i] = false
            }
        }
        for (j in 0..1) if (joyHover[j] === w) joyHover[j] = null
    }

    private fun closeAll() { wins.toList().forEach { closeWin(it) } }

    private fun recenter() {
        val n = wins.size; val hy = headYaw(); val hp = headPitch()
        wins.forEachIndexed { i, w -> w.yaw = hy + (i - (n - 1) / 2f) * 1.2f; w.pitch = hp - 0.05f }
        recenterControllers()
    }

    private fun onHeaderButton(w: Win, n: Int) {
        val wv = w.web ?: return
        when (n) {
            0 -> { w.desktop = !w.desktop; applyViewMode(wv, w.desktop); wv.reload() }
            1 -> wv.zoomOut()
            2 -> wv.zoomIn()
            else -> if (wv.canGoBack()) wv.goBack()
        }
    }

    private fun cell(i: Int): RectF {
        val columns = 4
        val rows = 3
        val cw = content.width() / columns
        val ch = content.height() / rows
        val l = content.left + (i % columns) * cw + 22
        val t = content.top + (i / columns) * ch + 8
        return RectF(l, t, l + cw - 44, t + ch - 52)
    }

    // ---------- desenho ----------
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
        }
        val now = SystemClock.uptimeMillis()
        for (w in wins) {
            project(w)
            val wv = w.web; val b = w.bmp
            if (wv != null && b != null && w.vis && wv.width > 0 && now - w.cap > 100) {
                w.cap = now; wv.draw(Canvas(b))
            }
        }
        updateInteraction()
        for (w in wins) if (w.vis) drawWin(c, w)
        drawTaskbar(c)
        drawHands(c)
        drawHud(c, now)
        text.textSize = 26f; text.textAlign = Paint.Align.CENTER; text.alpha = 160
        c.drawText(if (mode == 0) "Volume: distância das lentes" else "Volume: distorção", ew / 2f, eh - 40f, text)
        text.alpha = 255
    }

    private fun drawHud(c: Canvas, now: Long) {
        text.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        text.textAlign = Paint.Align.CENTER
        text.textSize = 22f
        var line = 0
        for (j in 0..1) {
            val jc = joy[j] ?: continue
            text.alpha = 190
            c.drawText(jc.status(), ew / 2f, 56f + line * 28f, text)
            line++
        }
        if (hudMsg.isNotEmpty() && now < hudUntil) {
            text.alpha = 235
            c.drawText(hudMsg, ew / 2f, 56f + line * 28f, text)
        }
        val cal = joy.firstOrNull { it != null && it.calibrating }
        if (cal != null) {
            fill.color = Color.argb(215, 8, 10, 16)
            c.drawRoundRect(RectF(ew / 2f - 400f, eh / 2f - 95f, ew / 2f + 400f, eh / 2f + 80f), 30f, 30f, fill)
            text.textSize = 24f; text.alpha = 190
            c.drawText(cal.calTitle(), ew / 2f, eh / 2f - 42f, text)
            text.textSize = 32f; text.alpha = 255
            c.drawText(cal.calBody(), ew / 2f, eh / 2f + 8f, text)
            fill.color = Color.argb(70, 255, 255, 255)
            c.drawRoundRect(RectF(ew / 2f - 300f, eh / 2f + 36f, ew / 2f + 300f, eh / 2f + 50f), 7f, 7f, fill)
            fill.color = Color.rgb(80, 190, 255)
            c.drawRoundRect(RectF(ew / 2f - 300f, eh / 2f + 36f, ew / 2f - 300f + 600f * cal.calProgress, eh / 2f + 50f), 7f, 7f, fill)
        }
        text.alpha = 255
    }

    private fun hoverW(w: Win, r: RectF): Boolean {
        for (i in 0 until SLOTS) if (active[i]) { toLocal(w, px[i], py[i]); if (r.contains(lxv, lyv)) return true }
        return false
    }

    private fun hoverS(r: RectF): Boolean {
        for (i in 0 until SLOTS) if (active[i] && r.contains(px[i], py[i])) return true
        return false
    }

    private fun drawWin(c: Canvas, w: Win) {
        c.save(); c.translate(w.sx, w.sy); c.rotate(w.ang); c.scale(w.k, w.k)
        fill.color = Color.argb(238, 28, 28, 34)
        c.drawRoundRect(panel, 48f, 48f, fill)
        text.textAlign = Paint.Align.LEFT; text.textSize = 34f
        c.drawText(w.title, -WW / 2 + 36, -WH / 2 + 48, text)
        if (w.type == 0) {
            text.textSize = 21f
            text.alpha = 175
            c.drawText("Selecione um aplicativo para abrir uma janela no ambiente", -WW / 2 + 36, -WH / 2 + 72, text)
            text.alpha = 255
        }
        val hc = hoverW(w, RectF(closeX - closeR, closeY - closeR, closeX + closeR, closeY + closeR))
        fill.color = Color.argb(if (hc) 255 else 190, 220, 60, 60)
        c.drawCircle(closeX, closeY, closeR, fill)
        stroke.color = Color.WHITE; stroke.strokeWidth = 5f
        c.drawLine(closeX - 10, closeY - 10, closeX + 10, closeY + 10, stroke)
        c.drawLine(closeX - 10, closeY + 10, closeX + 10, closeY - 10, stroke)
        if (w.type == 0) {
            sites.forEachIndexed { i, s ->
                val r = cell(i)
                fill.color = s.color
                c.drawRoundRect(r, 28f, 28f, fill)
                if (hoverW(w, r)) {
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = 8f
                    c.drawRoundRect(r, 28f, 28f, stroke)
                }
                text.textAlign = Paint.Align.CENTER
                text.textSize = 66f
                text.typeface = Typeface.create("sans-serif-bold", Typeface.BOLD)
                c.drawText(s.name.take(1), r.centerX(), r.centerY() + 22, text)
                text.textSize = 25f
                text.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                c.drawText(s.name, r.centerX(), r.bottom + 31, text)
            }
        } else {
            // botões de visualização no cabeçalho
            val labels = arrayOf(if (w.desktop) "PC" else "CEL", "-", "+", "<")
            text.textAlign = Paint.Align.CENTER
            text.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            for (n in 0..3) {
                val r = btn(n)
                fill.color = Color.argb(if (hoverW(w, r)) 150 else 60, 255, 255, 255)
                c.drawCircle(r.centerX(), r.centerY(), btnR, fill)
                text.textSize = if (n == 0) 19f else 32f
                c.drawText(labels[n], r.centerX(), r.centerY() + if (n == 0) 7f else 11f, text)
            }
            text.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

            val b = w.bmp
            // a página renderizada em resolução maior (CW x CH) é reduzida para caber inteira na janela
            if (b != null) c.drawBitmap(b, null, content, bmpP)
            text.textAlign = Paint.Align.CENTER; text.textSize = 30f
            if (w.web?.progress ?: 100 < 100) c.drawText("Carregando...", 0f, WH / 2 - 30, text)
        }
        val held = (0 until SLOTS).any { grab[it] === w }
        fill.color = Color.argb(if (held) 255 else if (hoverW(w, bar)) 230 else 150, 255, 255, 255)
        val pill = RectF(-110f, WH / 2 + 30, 110f, WH / 2 + 50)
        if (held || hoverW(w, bar)) pill.inset(-26f, -3f)
        c.drawRoundRect(pill, 12f, 12f, fill)
        c.restore()
    }

    // dock: 0 Software, 1 Recent., 2 Joy-Con (calibrar), 3 Fechar
    private fun tb(i: Int): RectF {
        val center = ew / 2f
        val spacing = 116f
        val x = center + (i - 1.5f) * spacing
        return RectF(x - 42f, eh - 166f, x + 42f, eh - 82f)
    }

    private fun drawTaskbar(c: Canvas) {
        val dock = RectF(ew / 2f - 276f, eh - 184f, ew / 2f + 276f, eh - 58f)
        fill.color = Color.argb(232, 22, 24, 31)
        c.drawRoundRect(dock, 38f, 38f, fill)
        stroke.color = Color.argb(95, 255, 255, 255)
        stroke.strokeWidth = 2f
        c.drawRoundRect(dock, 38f, 38f, stroke)

        val labels = arrayOf("Software", "Recent.", "Joy-Con", "Fechar")
        for (i in 0..3) {
            val r = tb(i)
            val hovered = hoverS(r)
            fill.color = if (hovered) Color.argb(100, 255, 255, 255) else Color.argb(35, 255, 255, 255)
            c.drawRoundRect(r, 24f, 24f, fill)
            val x = r.centerX()
            val y = r.centerY() - 5f
            fill.color = Color.WHITE
            stroke.color = Color.WHITE
            stroke.strokeWidth = 5f
            when (i) {
                0 -> for (a in -1..1) for (b in -1..1) {
                    c.drawRoundRect(RectF(x + a * 15f - 5f, y + b * 15f - 5f,
                        x + a * 15f + 5f, y + b * 15f + 5f), 3f, 3f, fill)
                }
                1 -> {
                    c.drawRoundRect(RectF(x - 23f, y - 17f, x + 17f, y + 19f), 5f, 5f, stroke)
                    c.drawLine(x - 12f, y - 25f, x + 26f, y - 25f, stroke)
                    c.drawLine(x + 26f, y - 25f, x + 26f, y + 12f, stroke)
                }
                2 -> {
                    c.drawRoundRect(RectF(x - 11f, y - 26f, x + 11f, y + 26f), 9f, 9f, stroke)
                    c.drawCircle(x, y - 11f, 4.5f, fill)
                    c.drawCircle(x, y + 10f, 3f, fill)
                }
                else -> {
                    c.drawLine(x - 17f, y - 17f, x + 17f, y + 17f, stroke)
                    c.drawLine(x - 17f, y + 17f, x + 17f, y - 17f, stroke)
                }
            }
            text.textAlign = Paint.Align.CENTER
            text.textSize = 18f
            text.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            text.alpha = 225
            c.drawText(labels[i], x, dock.bottom - 12f, text)
            text.alpha = 255
        }
        val opened = wins.count { it.type != 0 }
        if (opened > 0) {
            fill.color = Color.rgb(80, 190, 255)
            c.drawCircle(dock.right - 20f, dock.top + 20f, 7f, fill)
        }
    }

    // ---------- mãos ----------
    private fun X(h: FloatArray, i: Int) = offX + h[2 * i] * fw * scale
    private fun Y(h: FloatArray, i: Int) = offY + h[2 * i + 1] * fh * scale

    private fun windowAt(i: Int): Win? {
        for (w in wins.reversed()) {
            if (!w.vis) continue
            toLocal(w, px[i], py[i])
            if (panel.contains(lxv, lyv)) return w
        }
        return null
    }

    private fun updateInteraction() {
        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastInt) / 1000f).coerceIn(0.001f, 0.1f)
        lastInt = now
        val hs = if (now - handsT < 300) hands.sortedBy { it[0] } else emptyList()

        // ---- mãos pela câmera (slots 0 e 1) ----
        for (i in 0..1) {
            if (i >= hs.size) { releaseTouch(i); active[i] = false; pinching[i] = false; grab[i] = null; cur[i] = null; continue }
            val h = hs[i]; cur[i] = h
            // lado da mão: com 2 mãos vale a ordem; com 1 mão, pela posição na imagem
            val side = if (hs.size >= 2) i else if (h[0] < 0.5f) 0 else 1
            val jc = joy[side]
            if (jc != null && jc.poseValid) {
                // esse lado está sendo controlado pelo Joy-Con: a mão da câmera fica só visual
                releaseTouch(i); active[i] = false; pinching[i] = false; grab[i] = null
                continue
            }
            val forced = jc != null && jc.trigger   // Joy-Con sem IMU: o gatilho vira "pinça" da mão visível
            val was0 = active[i]
            active[i] = true
            val palm = hypot(X(h, 0) - X(h, 9), Y(h, 0) - Y(h, 9)).coerceAtLeast(1f)
            val d = hypot(X(h, 4) - X(h, 8), Y(h, 4) - Y(h, 8)) / palm
            val nx = (X(h, 4) + X(h, 8)) / 2f; val ny = (Y(h, 4) + Y(h, 8)) / 2f
            if (!was0) { px[i] = nx; py[i] = ny } else { px[i] += (nx - px[i]) * 0.5f; py[i] += (ny - py[i]) * 0.5f }
            val was = pinching[i]
            pinching[i] = if (was) (d < 0.45f || forced) else (d < 0.28f || forced)
            if (pinching[i] && !was) onPinchStart(i)
            if (!pinching[i]) { releaseTouch(i); grab[i] = null }
            grab[i]?.let { w ->
                unproject(px[i] - gox[i], py[i] - goy[i]); w.yaw = uy; w.pitch = up
            }
            touchWin[i]?.let { sendTouch(it, i, MotionEvent.ACTION_MOVE) }
        }

        // ---- Joy-Cons (slots 2 e 3) ----
        for (j in 0..1) {
            val i = 2 + j
            val jc = joy[j]
            if (jc == null || !jc.poseValid) {
                releaseTouch(i); active[i] = false; pinching[i] = false; grab[i] = null; joyHover[j] = null
                continue
            }
            // raio da mão na direção do controle, cruzando a esfera onde ficam as janelas
            val b = jc.ox * jc.fx + jc.oy * jc.fy + jc.oz * jc.fz
            val c0 = jc.ox * jc.ox + jc.oy * jc.oy + jc.oz * jc.oz - JOY_DIST * JOY_DIST
            val t = -b + sqrt(max(b * b - c0, 0f))
            val pxw = jc.ox + t * jc.fx
            val pyw = jc.oy + t * jc.fy
            val pzw = jc.oz + t * jc.fz
            val yaw = atan2(pxw, pyw)
            val pit = asin((pzw / JOY_DIST).coerceIn(-1f, 1f))
            if (projDir(yaw, pit)) {
                if (!active[i]) { px[i] = tx; py[i] = ty } else { px[i] += (tx - px[i]) * 0.6f; py[i] += (ty - py[i]) * 0.6f }
                active[i] = true
            } else if (!active[i]) {
                releaseTouch(i); pinching[i] = false; grab[i] = null; joyHover[j] = null
                continue
            }
            val was = pinching[i]
            pinching[i] = jc.trigger
            if (pinching[i] && !was) { onPinchStart(i); jc.pulse(18, 160) }
            if (!pinching[i]) { releaseTouch(i); grab[i] = null }
            grab[i]?.let { w ->
                unproject(px[i] - gox[i], py[i] - goy[i]); w.yaw = uy; w.pitch = up
            }
            touchWin[i]?.let { sendTouch(it, i, MotionEvent.ACTION_MOVE) }

            val hw = windowAt(i)
            joyHover[j] = hw
            if (hw != null && hw.type == 1 && (jc.stickX != 0f || jc.stickY != 0f)) {
                sendScroll(hw, i, jc.stickX, jc.stickY, dt)
            }
        }
    }

    private fun sendTouch(w: Win, i: Int, action: Int) {
        val wv = w.web ?: return
        toLocal(w, px[i], py[i])
        // converte coordenadas da janela (área de conteúdo) para a resolução interna do WebView
        val x = ((lxv - content.left) * CW / content.width()).coerceIn(0f, CW - 1f)
        val y = ((lyv - content.top) * CH / content.height()).coerceIn(0f, CH - 1f)
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downT[i] = now
        val e = MotionEvent.obtain(downT[i], now, action, x, y, 0)
        wv.dispatchTouchEvent(e); e.recycle()
    }

    // rolagem da página pelo analógico (evento de roda de mouse sobre o ponto apontado)
    private fun sendScroll(w: Win, i: Int, sx: Float, sy: Float, dt: Float) {
        val wv = w.web ?: return
        toLocal(w, px[i], py[i])
        if (!content.contains(lxv, lyv)) return
        val x = ((lxv - content.left) * CW / content.width()).coerceIn(0f, CW - 1f)
        val y = ((lyv - content.top) * CH / content.height()).coerceIn(0f, CH - 1f)
        val pp = MotionEvent.PointerProperties()
        pp.id = 0
        pp.toolType = MotionEvent.TOOL_TYPE_MOUSE
        val pc = MotionEvent.PointerCoords()
        pc.x = x
        pc.y = y
        pc.setAxisValue(MotionEvent.AXIS_VSCROLL, -sy * SCROLL_RATE * dt)
        pc.setAxisValue(MotionEvent.AXIS_HSCROLL, sx * SCROLL_RATE * dt)
        val now = SystemClock.uptimeMillis()
        val e = MotionEvent.obtain(
            now, now, MotionEvent.ACTION_SCROLL, 1, arrayOf(pp), arrayOf(pc),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
        )
        wv.dispatchGenericMotionEvent(e); e.recycle()
    }

    private fun releaseTouch(i: Int) {
        touchWin[i]?.let { sendTouch(it, i, MotionEvent.ACTION_UP) }
        touchWin[i] = null
    }

    private fun onPinchStart(i: Int) {
        for (b in 0..3) if (tb(b).contains(px[i], py[i])) {
            when (b) { 0 -> openLauncher(); 1 -> recenter(); 2 -> calibrateJoy(); else -> closeAll() }
            return
        }
        for (w in wins.reversed()) {
            if (!w.vis) continue
            toLocal(w, px[i], py[i]); val x = lxv; val y = lyv
            if (!panel.contains(x, y) && !bar.contains(x, y)) continue
            front(w)
            if (hypot(x - closeX, y - closeY) < closeR + 14) { closeWin(w); return }
            if (w.type == 1) {
                for (n in 0..3) if (btn(n).contains(x, y)) { onHeaderButton(w, n); return }
            }
            if (bar.contains(x, y) || header.contains(x, y)) {
                grab[i] = w; gox[i] = px[i] - w.sx; goy[i] = py[i] - w.sy; return
            }
            if (content.contains(x, y)) {
                if (w.type == 0) {
                    for (s in sites.indices) if (cell(s).contains(x, y)) { spawn(1, sites[s].name, sites[s].url); return }
                } else { touchWin[i] = w; sendTouch(w, i, MotionEvent.ACTION_DOWN) }
            }
            return
        }
    }

    private fun drawHands(c: Canvas) {
        for (i in 0..1) {
            val h = cur[i] ?: continue
            stroke.color = Color.argb(150, 255, 255, 255); stroke.strokeWidth = 4f
            var b = 0
            while (b < bones.size) { c.drawLine(X(h, bones[b]), Y(h, bones[b]), X(h, bones[b + 1]), Y(h, bones[b + 1]), stroke); b += 2 }
            fill.color = Color.argb(200, 255, 255, 255)
            for (p in 0 until 21) c.drawCircle(X(h, p), Y(h, p), 6f, fill)
            if (!active[i]) continue
            if (pinching[i]) { fill.color = Color.WHITE; c.drawCircle(px[i], py[i], 15f, fill) }
            else { stroke.color = Color.WHITE; stroke.strokeWidth = 5f; c.drawCircle(px[i], py[i], 28f, stroke) }
        }
        // ponteiros dos Joy-Cons
        val cyan = Color.rgb(80, 190, 255)
        for (j in 0..1) {
            val i = 2 + j
            if (!active[i]) continue
            if (pinching[i]) { fill.color = cyan; c.drawCircle(px[i], py[i], 16f, fill) }
            else {
                stroke.color = cyan; stroke.strokeWidth = 5f; c.drawCircle(px[i], py[i], 26f, stroke)
                fill.color = cyan; c.drawCircle(px[i], py[i], 5f, fill)
            }
            val jc = joy[j] ?: continue
            val hl = sqrt(jc.hx * jc.hx + jc.hy * jc.hy + jc.hz * jc.hz).coerceAtLeast(0.01f)
            if (projDir(atan2(jc.hx, jc.hy), asin((jc.hz / hl).coerceIn(-1f, 1f)))) {
                stroke.color = Color.argb(110, 80, 190, 255); stroke.strokeWidth = 4f
                c.drawLine(tx, ty, px[i], py[i], stroke)
                fill.color = Color.argb(200, 80, 190, 255)
                c.drawCircle(tx, ty, 9f, fill)
            }
        }
    }
}
