package com.example.vrboxhands

import android.content.Context
import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs

/**
 * Detecta Joy-Cons pareados por Bluetooth (o Android os enxerga como gamepads),
 * liga os sensores de cada um e repassa botões/analógico para a VrView.
 *
 * Mapeamento dos botões (ajuste aqui se o seu aparelho mapear diferente):
 *   gatilhos (ZR/ZL/R/L) e A ... selecionar / pinçar / arrastar
 *   analógico ................... rolar a página sob o ponteiro
 *   B ........................... voltar      X / Y ... zoom + / -
 *   clique do analógico ......... alterna PC / Cel
 *   + (START) ................... abrir/trazer o Software
 *   - (SELECT) .................. recentralizar os controles
 *   HOME (MODE) ................. calibrar este Joy-Con
 */
class JoyConManager(ctx: Context, private val vr: VrView) : InputManager.InputDeviceListener {
    private val im = ctx.getSystemService(Context.INPUT_SERVICE) as InputManager
    private val byId = HashMap<Int, JoyCon>()
    private var running = false

    fun start() {
        if (running) return
        running = true
        im.registerInputDeviceListener(this, null)
        val ids = im.inputDeviceIds.toSet()
        for (id in byId.keys.toList()) if (id !in ids) remove(id)
        for (id in ids) {
            val jc = byId[id]
            if (jc != null) {
                val d = im.getInputDevice(id)
                if (d != null) jc.attach(d)
            } else add(id)
        }
    }

    fun stop() {
        if (!running) return
        running = false
        im.unregisterInputDeviceListener(this)
        byId.values.forEach { it.detach() }
    }

    // ---------- dispositivos ----------
    private fun isJoyCon(d: InputDevice): Boolean {
        if (d.isVirtual) return false
        val src = d.sources
        val pad = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        val n = d.name ?: ""
        return pad && (d.vendorId == 0x057e || n.contains("Joy-Con", true) || n.contains("JoyCon", true))
    }

    private fun handOf(d: InputDevice): Int {
        val n = d.name ?: ""
        return when {
            n.contains("(L)") || n.contains("Left", true) || d.productId == 0x2006 -> 0
            n.contains("(R)") || n.contains("Right", true) || d.productId == 0x2007 -> 1
            else -> 1
        }
    }

    private fun add(id: Int) {
        val d = im.getInputDevice(id) ?: return
        if (!isJoyCon(d) || byId.containsKey(id)) return
        var hand = handOf(d)
        if (vr.joy[hand] != null) {
            if (vr.joy[1 - hand] == null) hand = 1 - hand else return
        }
        val jc = JoyCon(id, d.name ?: "Joy-Con", hand)
        jc.attach(d)
        byId[id] = jc
        vr.setJoy(hand, jc)
    }

    private fun remove(id: Int) {
        val jc = byId.remove(id) ?: return
        jc.detach()
        vr.clearJoy(jc)
    }

    override fun onInputDeviceAdded(deviceId: Int) = add(deviceId)

    override fun onInputDeviceRemoved(deviceId: Int) = remove(deviceId)

    override fun onInputDeviceChanged(deviceId: Int) {
        val jc = byId[deviceId] ?: return
        if (jc.hasImu) return
        val d = im.getInputDevice(deviceId) ?: return
        jc.attach(d)
    }

    // ---------- eventos ----------
    fun handleKey(ev: KeyEvent): Boolean {
        val jc = byId[ev.deviceId] ?: return false
        val code = ev.keyCode
        val down = ev.action == KeyEvent.ACTION_DOWN

        val bit = when (code) {
            KeyEvent.KEYCODE_BUTTON_R2 -> 1
            KeyEvent.KEYCODE_BUTTON_R1 -> 2
            KeyEvent.KEYCODE_BUTTON_L2 -> 4
            KeyEvent.KEYCODE_BUTTON_L1 -> 8
            KeyEvent.KEYCODE_BUTTON_A -> 16
            else -> 0
        }
        if (bit != 0) {
            jc.trigMask = if (down) jc.trigMask or bit else jc.trigMask and bit.inv()
            jc.trigger = jc.trigMask != 0
            return true
        }
        if (down && ev.repeatCount == 0) {
            when (code) {
                KeyEvent.KEYCODE_BUTTON_START -> vr.joyCommand(CMD_LAUNCHER, jc.hand)
                KeyEvent.KEYCODE_BUTTON_SELECT -> vr.joyCommand(CMD_RECENTER, jc.hand)
                KeyEvent.KEYCODE_BUTTON_MODE -> {
                    if (jc.hasImu) jc.startCalibration()
                    else vr.showMsg("Este Joy-Con não expõe sensores (IMU) ao Android")
                }
                KeyEvent.KEYCODE_BUTTON_B -> vr.joyCommand(CMD_BACK, jc.hand)
                KeyEvent.KEYCODE_BUTTON_X -> vr.joyCommand(CMD_ZOOM_IN, jc.hand)
                KeyEvent.KEYCODE_BUTTON_Y -> vr.joyCommand(CMD_ZOOM_OUT, jc.hand)
                KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR ->
                    vr.joyCommand(CMD_VIEW, jc.hand)
            }
        }
        return true // consome tudo do Joy-Con (evita o B virar "voltar" e fechar o app)
    }

    fun handleMotion(ev: MotionEvent): Boolean {
        if ((ev.source and InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) return false
        val jc = byId[ev.deviceId] ?: return false
        if (ev.action != MotionEvent.ACTION_MOVE) return true
        var x = ev.getAxisValue(MotionEvent.AXIS_X)
        var y = ev.getAxisValue(MotionEvent.AXIS_Y)
        val z = ev.getAxisValue(MotionEvent.AXIS_Z)
        val rz = ev.getAxisValue(MotionEvent.AXIS_RZ)
        if (abs(z) + abs(rz) > abs(x) + abs(y)) { x = z; y = rz }
        if (abs(x) < 0.18f) x = 0f
        if (abs(y) < 0.18f) y = 0f
        jc.stickX = x
        jc.stickY = y
        return true
    }
}
