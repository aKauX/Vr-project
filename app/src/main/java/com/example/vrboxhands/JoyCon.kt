package com.example.vrboxhands

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.InputDevice
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

// Comandos enviados pelos botões do controle para a VrView
const val CMD_LAUNCHER = 0
const val CMD_RECENTER = 1
const val CMD_BACK = 2
const val CMD_ZOOM_IN = 3
const val CMD_ZOOM_OUT = 4
const val CMD_VIEW = 5

private const val JC_G = 9.80665f
private const val JC_NONE = 0
private const val JC_UP = 1      // passo 1: ponta para o teto
private const val JC_FWD = 2     // passo 2: ponta para a frente, nivelado
private const val JC_DONE = 3

private const val JC_ARM = 0.33f   // comprimento do antebraço (m) no modelo de braço
private const val JC_K = 60f       // mola do deslocamento por aceleração
private const val JC_C = 12f       // amortecimento
private const val JC_MAXD = 0.30f  // deslocamento máximo (m)

/**
 * Um Joy-Con conectado por Bluetooth (visto pelo Android como gamepad).
 *
 * - Botões/analógico: chegam pelo MainActivity -> JoyConManager.
 * - Movimento: giroscópio + acelerômetro via InputDevice.getSensorManager() (Android 12+),
 *   quando o sistema/kernel do aparelho expõe o IMU do controle.
 * - Orientação: filtro complementar (Mahony) em quaternion.
 * - Posição: modelo de braço (cotovelo como pivô) + pequeno deslocamento por aceleração
 *   linear, que volta ao centro por uma mola amortecida. É uma ESTIMATIVA, não rastreamento óptico.
 */
class JoyCon(val deviceId: Int, val name: String, val hand: Int) : SensorEventListener {

    // ---------- entrada ----------
    var trigMask = 0
    var trigger = false
    var stickX = 0f
    var stickY = 0f

    /** Yaw da cabeça atual (atualizado pela VrView). */
    var headYaw = 0f

    // ---------- sensores ----------
    var hasImu = false
        private set
    var imuNote = "aguardando sensores"
        private set
    private var sm: SensorManager? = null
    private var vib: Vibrator? = null
    private var lastGyroT = 0L
    private var lastImuMs = 0L
    private var autoStarted = false

    private var asx = 0f
    private var asy = 0f
    private var asz = 0f
    private var haveAccel = false

    // ---------- calibração ----------
    var calState = JC_NONE
        private set
    var calibrated = false
        private set
    private var calFail = ""
    private val m = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f) // sensor -> corpo (x dir, y frente, z cima)
    private val bias = FloatArray(3)
    private var gyroSign = 1f
    private val sumG = FloatArray(3)
    private val sumA = FloatArray(3)
    private var sumN = 0
    private var sumT = 0f
    private val axisUp = FloatArray(3)
    private val rotInt = FloatArray(3)

    val calibrating: Boolean
        get() = calState == JC_UP || calState == JC_FWD

    val calProgress: Float
        get() = (sumT / calDur()).coerceIn(0f, 1f)

    val poseValid: Boolean
        get() = calState == JC_DONE && hasImu && SystemClock.uptimeMillis() - lastImuMs < 600L

    // ---------- fusão ----------
    private var qw = 1f
    private var qx = 0f
    private var qy = 0f
    private var qz = 0f
    private var yawOff = 0f
    private var bodyYaw = 0f

    // deslocamento por aceleração (referencial do corpo)
    private var dsx = 0f
    private var dsy = 0f
    private var dsz = 0f
    private var dvx = 0f
    private var dvy = 0f
    private var dvz = 0f

    // ---------- saída (mundo da cabeça: x direita, y frente, z cima) ----------
    var fx = 0f   // direção para onde o controle aponta
    var fy = 1f
    var fz = 0f
    var ox = 0f   // origem do raio em relação à posição neutra
    var oy = 0f
    var oz = 0f
    var hx = 0f   // posição estimada da mão em relação à cabeça
    var hy = 0.4f
    var hz = -0.5f

    // ====================================================================
    @Suppress("DEPRECATION")
    fun attach(d: InputDevice) {
        detach()
        vib = try {
            if (Build.VERSION.SDK_INT >= 31) d.vibratorManager.defaultVibrator else d.vibrator
        } catch (_: Throwable) {
            null
        }
        if (Build.VERSION.SDK_INT < 31) {
            hasImu = false
            imuNote = "requer Android 12 ou superior"
            return
        }
        try {
            val s = d.sensorManager
            val g = s.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            val a = s.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (g == null || a == null) {
                hasImu = false
                imuNote = "o Android deste aparelho não expõe o IMU do controle"
                return
            }
            sm = s
            lastGyroT = 0L
            haveAccel = false
            s.registerListener(this, g, 8000)
            s.registerListener(this, a, 8000)
            hasImu = true
            imuNote = "ok"
        } catch (_: Throwable) {
            hasImu = false
            imuNote = "falha ao abrir os sensores"
        }
    }

    fun detach() {
        sm?.unregisterListener(this)
        sm = null
        trigMask = 0
        trigger = false
        stickX = 0f
        stickY = 0f
    }

    fun pulse(ms: Long, amp: Int = 140) {
        val v = vib ?: return
        try {
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(ms, amp))
            else @Suppress("DEPRECATION") v.vibrate(ms)
        } catch (_: Throwable) {
        }
    }

    fun status(): String {
        val n = if (hand == 0) "Joy-Con L" else "Joy-Con R"
        return when {
            !hasImu -> "$n: botões e analógico OK · sem IMU ($imuNote)"
            calibrating -> "$n: calibrando…"
            !calibrated -> "$n: sem calibração (HOME ou ícone Joy-Con)"
            !poseValid -> "$n: sem sinal do IMU"
            else -> "$n: movimento ativo (6DoF estimado)"
        }
    }

    // ====================================================================
    // Calibração guiada em 2 passos
    // ====================================================================
    fun startCalibration() {
        if (!hasImu) return
        calState = JC_UP
        calFail = ""
        resetSum()
    }

    fun calTitle(): String =
        "Calibração ${if (hand == 0) "Joy-Con L" else "Joy-Con R"} · passo ${if (calState == JC_UP) 1 else 2}/2"

    fun calBody(): String = when {
        SystemClock.uptimeMillis() - lastImuMs > 1500L -> "Aguardando dados do IMU…"
        calFail.isNotEmpty() -> calFail
        calState == JC_UP -> "Aponte o Joy-Con para o TETO e fique parado"
        else -> "Olhe e aponte para a FRENTE e fique parado"
    }

    private fun calDur(): Float = if (calState == JC_UP) 1.2f else 1.6f

    private fun resetSum() {
        sumG.fill(0f)
        sumA.fill(0f)
        sumN = 0
        sumT = 0f
    }

    private fun calSample(gx: Float, gy: Float, gz: Float, dt: Float) {
        if (calState == JC_FWD) {
            // integra a rotação do passo 1 -> 2 para checar o sentido do giroscópio
            rotInt[0] += gx * dt
            rotInt[1] += gy * dt
            rotInt[2] += gz * dt
        }
        val gm = sqrt(gx * gx + gy * gy + gz * gz)
        val an = sqrt(asx * asx + asy * asy + asz * asz)
        if (gm > 0.35f || abs(an - JC_G) > 1.5f) {
            resetSum()
            return
        }
        sumG[0] += gx; sumG[1] += gy; sumG[2] += gz
        sumA[0] += asx; sumA[1] += asy; sumA[2] += asz
        sumN++
        sumT += dt
        if (sumT >= calDur()) finishStep()
    }

    private fun finishStep() {
        val n = max(sumN, 1).toFloat()
        var ux = sumA[0] / n
        var uy = sumA[1] / n
        var uz = sumA[2] / n
        val un = sqrt(ux * ux + uy * uy + uz * uz)
        if (un < 1f) { resetSum(); return }
        ux /= un; uy /= un; uz /= un

        if (calState == JC_UP) {
            axisUp[0] = ux; axisUp[1] = uy; axisUp[2] = uz
            calState = JC_FWD
            calFail = ""
            rotInt.fill(0f)
            resetSum()
            pulse(25)
            return
        }

        // passo 2: (ux,uy,uz) = "cima" do controle; axisUp = "frente" do controle
        val dotFU = axisUp[0] * ux + axisUp[1] * uy + axisUp[2] * uz
        if (abs(dotFU) > 0.5f) {
            calFail = "Os passos ficaram parecidos. Refaça: ponta para o TETO"
            calState = JC_UP
            resetSum()
            return
        }

        // sentido do giroscópio (se o sensor for "espelhado", inverte o sinal)
        val rm = sqrt(rotInt[0] * rotInt[0] + rotInt[1] * rotInt[1] + rotInt[2] * rotInt[2])
        gyroSign = 1f
        if (rm > 0.8f) {
            val cx = axisUp[1] * uz - axisUp[2] * uy
            val cy = axisUp[2] * ux - axisUp[0] * uz
            val cz = axisUp[0] * uy - axisUp[1] * ux
            val s = rotInt[0] * cx + rotInt[1] * cy + rotInt[2] * cz
            if (s > 0f) gyroSign = -1f
        }

        var ffx = axisUp[0] - dotFU * ux
        var ffy = axisUp[1] - dotFU * uy
        var ffz = axisUp[2] - dotFU * uz
        val fn = sqrt(ffx * ffx + ffy * ffy + ffz * ffz)
        ffx /= fn; ffy /= fn; ffz /= fn
        // x = frente × cima (referencial destro: x direita, y frente, z cima)
        val xx = ffy * uz - ffz * uy
        val xy = ffz * ux - ffx * uz
        val xz = ffx * uy - ffy * ux
        m[0] = xx; m[1] = xy; m[2] = xz
        m[3] = ffx; m[4] = ffy; m[5] = ffz
        m[6] = ux; m[7] = uy; m[8] = uz

        bias[0] = sumG[0] / n; bias[1] = sumG[1] / n; bias[2] = sumG[2] / n

        qw = 1f; qx = 0f; qy = 0f; qz = 0f
        yawOff = headYaw
        bodyYaw = headYaw
        dsx = 0f; dsy = 0f; dsz = 0f
        dvx = 0f; dvy = 0f; dvz = 0f
        calFail = ""
        calibrated = true
        calState = JC_DONE
        pulse(60, 200)
    }

    /** Recentraliza: o que o controle aponta agora passa a ser "para a frente" (direção da cabeça). */
    fun recenterYaw(hy: Float) {
        val r01 = 2f * (qx * qy - qw * qz)
        val r11 = 1f - 2f * (qx * qx + qz * qz)
        yawOff = hy - atan2(r01, r11)
        bodyYaw = hy
        dsx = 0f; dsy = 0f; dsz = 0f
        dvx = 0f; dvy = 0f; dvz = 0f
        pulse(30)
    }

    // ====================================================================
    // Sensores
    // ====================================================================
    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                asx = e.values[0]; asy = e.values[1]; asz = e.values[2]
                haveAccel = true
            }
            Sensor.TYPE_GYROSCOPE -> {
                val t = e.timestamp
                val dt = if (lastGyroT == 0L) 0f else ((t - lastGyroT) * 1e-9f).coerceAtMost(0.05f)
                lastGyroT = t
                lastImuMs = SystemClock.uptimeMillis()
                if (!haveAccel || dt <= 0f) return
                process(e.values[0], e.values[1], e.values[2], dt)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun process(gx: Float, gy: Float, gz: Float, dt: Float) {
        if (calState == JC_NONE && !autoStarted) {
            autoStarted = true
            startCalibration()
        }
        if (calState == JC_UP || calState == JC_FWD) {
            calSample(gx, gy, gz, dt)
            return
        }
        if (calState != JC_DONE) return

        // atualização lenta do bias do giroscópio quando o controle está parado
        val d0 = gx - bias[0]
        val d1 = gy - bias[1]
        val d2 = gz - bias[2]
        if (d0 * d0 + d1 * d1 + d2 * d2 < 0.0016f) {
            bias[0] += d0 * 0.01f
            bias[1] += d1 * 0.01f
            bias[2] += d2 * 0.01f
        }

        val sx = (gx - bias[0]) * gyroSign
        val sy = (gy - bias[1]) * gyroSign
        val sz = (gz - bias[2]) * gyroSign
        val bgx = m[0] * sx + m[1] * sy + m[2] * sz
        val bgy = m[3] * sx + m[4] * sy + m[5] * sz
        val bgz = m[6] * sx + m[7] * sy + m[8] * sz
        val bax = m[0] * asx + m[1] * asy + m[2] * asz
        val bay = m[3] * asx + m[4] * asy + m[5] * asz
        val baz = m[6] * asx + m[7] * asy + m[8] * asz

        fuse(bgx, bgy, bgz, bax, bay, baz, dt)
        updatePose(dt, bax, bay, baz)
    }

    /** Filtro complementar (Mahony): giroscópio + correção de inclinação pela gravidade. */
    private fun fuse(gx0: Float, gy0: Float, gz0: Float, ax: Float, ay: Float, az: Float, dt: Float) {
        var gx = gx0
        var gy = gy0
        var gz = gz0
        val an = sqrt(ax * ax + ay * ay + az * az)
        if (an > 1f) {
            val dev = abs(an - JC_G)
            val kp = if (dev < 1.5f) 1.2f else if (dev < 4f) 0.3f else 0f
            if (kp > 0f) {
                val mx = ax / an
                val my = ay / an
                val mz = az / an
                val vx = 2f * (qx * qz - qw * qy)
                val vy = 2f * (qw * qx + qy * qz)
                val vz = qw * qw - qx * qx - qy * qy + qz * qz
                gx += kp * (my * vz - mz * vy)
                gy += kp * (mz * vx - mx * vz)
                gz += kp * (mx * vy - my * vx)
            }
        }
        val h = 0.5f * dt
        val nw = qw + h * (-qx * gx - qy * gy - qz * gz)
        val nx = qx + h * (qw * gx + qy * gz - qz * gy)
        val ny = qy + h * (qw * gy - qx * gz + qz * gx)
        val nz = qz + h * (qw * gz + qx * gy - qy * gx)
        val inv = 1f / sqrt(nw * nw + nx * nx + ny * ny + nz * nz)
        qw = nw * inv; qx = nx * inv; qy = ny * inv; qz = nz * inv
    }

    private fun updatePose(dt: Float, ax: Float, ay: Float, az: Float) {
        val r00 = 1f - 2f * (qy * qy + qz * qz)
        val r01 = 2f * (qx * qy - qw * qz)
        val r02 = 2f * (qx * qz + qw * qy)
        val r10 = 2f * (qx * qy + qw * qz)
        val r11 = 1f - 2f * (qx * qx + qz * qz)
        val r12 = 2f * (qy * qz - qw * qx)
        val r20 = 2f * (qx * qz - qw * qy)
        val r21 = 2f * (qy * qz + qw * qx)
        val r22 = 1f - 2f * (qx * qx + qy * qy)

        // frente do controle e aceleração linear (sem gravidade) no mundo da fusão
        val ffx = r01
        val ffy = r11
        val ffz = r21
        val lax = r00 * ax + r01 * ay + r02 * az
        val lay = r10 * ax + r11 * ay + r12 * az
        val laz = r20 * ax + r21 * ay + r22 * az - JC_G

        // gira em torno da vertical para alinhar com a cabeça (yawOff)
        val cy = cos(yawOff)
        val sy = sin(yawOff)
        val wfx = ffx * cy + ffy * sy
        val wfy = -ffx * sy + ffy * cy
        val wax = lax * cy + lay * sy
        val way = -lax * sy + lay * cy
        fx = wfx
        fy = wfy
        fz = ffz

        // referencial do corpo (yaw do corpo = yaw da cabeça na última recentralização)
        val cb = cos(bodyYaw)
        val sb = sin(bodyYaw)
        val lfx = wfx * cb - wfy * sb
        val lfy = wfx * sb + wfy * cb
        val lacx = wax * cb - way * sb
        val lacy = wax * sb + way * cb

        // deslocamento por aceleração: mola amortecida (volta ao centro quando para)
        dvx += (lacx - JC_K * dsx - JC_C * dvx) * dt
        dvy += (lacy - JC_K * dsy - JC_C * dvy) * dt
        dvz += (laz - JC_K * dsz - JC_C * dvz) * dt
        dsx += dvx * dt
        dsy += dvy * dt
        dsz += dvz * dt
        val dl = sqrt(dsx * dsx + dsy * dsy + dsz * dsz)
        if (dl > JC_MAXD) {
            val k = JC_MAXD / dl
            dsx *= k; dsy *= k; dsz *= k
        }

        // modelo de braço: a mão gira em torno do cotovelo
        val baseX = if (hand == 0) -0.21f else 0.21f
        val oxl = JC_ARM * lfx + dsx
        val oyl = JC_ARM * (lfy - 1f) + dsy
        val ozl = JC_ARM * ffz + dsz
        ox = oxl * cb + oyl * sb
        oy = -oxl * sb + oyl * cb
        oz = ozl

        val hxl = baseX + JC_ARM * lfx + dsx
        val hyl = 0.08f + JC_ARM * lfy + dsy
        val hzl = -0.50f + JC_ARM * ffz + dsz
        hx = hxl * cb + hyl * sb
        hy = -hxl * sb + hyl * cb
        hz = hzl
    }
}
