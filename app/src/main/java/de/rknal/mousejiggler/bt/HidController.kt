package de.rknal.mousejiggler.bt

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppQosSettings
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executor
import java.util.concurrent.Executors

data class HidState(
    val bluetoothOn: Boolean = false,
    /** HID-Profil ist verfügbar und die "Maus" ist beim System registriert. */
    val registered: Boolean = false,
    val hostName: String? = null,
    val hostAddress: String? = null,
    val connecting: Boolean = false,
    val error: String? = null,
    /** Die letzten Diagnose-Meldungen (für die Fehlersuche in der UI). */
    val log: List<String> = emptyList(),
) {
    val connected: Boolean get() = hostAddress != null && !connecting
}

/**
 * Lässt das Handy per Bluetooth wie eine Maus (HID-Gerät) auftreten.
 * Läuft als Singleton, damit Activity und Service denselben Zustand teilen.
 */
@SuppressLint("MissingPermission")
object HidController {

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private val MOUSE_BODY = intArrayOf(
        0x09, 0x02, 0xA1, 0x01, 0x09, 0x01, 0xA1, 0x00,
        0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01,
        0x95, 0x03, 0x75, 0x01, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x05, 0x81, 0x03,
        0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38,
        0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x03, 0x81, 0x06,
        0xC0, 0xC0,
    )

    private val KEYBOARD_BODY = intArrayOf(
        0x09, 0x06, 0xA1, 0x01,
        0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01,
        0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
        0x95, 0x05, 0x75, 0x01, 0x05, 0x08, 0x19, 0x01, 0x29, 0x05, 0x91, 0x02,
        0x95, 0x01, 0x75, 0x03, 0x91, 0x01,
        0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00,
        0xC0,
    )

    /** Kompatibilitätsmodi: 0 = Maus pur, 1 = Maus mit Report-ID, 2 = Tastatur + Maus (Combo). */
    val MODES = listOf("Standard (Maus)", "Maus mit Report-ID", "Combo (Tastatur + Maus)")

    private fun descriptorFor(mode: Int): ByteArray = when (mode) {
        1 -> b(0x05, 0x01) + b(*MOUSE_BODY.sliceArray(0..3)) + b(0x85, 0x01) + b(*MOUSE_BODY.sliceArray(4 until MOUSE_BODY.size))
        2 -> b(0x05, 0x01) + b(*KEYBOARD_BODY.sliceArray(0..3)) + b(0x85, 0x01) + b(*KEYBOARD_BODY.sliceArray(4 until KEYBOARD_BODY.size)) +
            b(0x05, 0x01) + b(*MOUSE_BODY.sliceArray(0..3)) + b(0x85, 0x02) + b(*MOUSE_BODY.sliceArray(4 until MOUSE_BODY.size))
        else -> b(0x05, 0x01) + b(*MOUSE_BODY)
    }

    private fun subclassFor(mode: Int): Byte =
        if (mode == 2) BluetoothHidDevice.SUBCLASS1_COMBO else BluetoothHidDevice.SUBCLASS1_MOUSE

    private fun reportIdFor(mode: Int): Int = when (mode) { 1 -> 1; 2 -> 2; else -> 0 }

    fun mode(context: Context): Int =
        context.applicationContext.getSharedPreferences("hid", Context.MODE_PRIVATE).getInt("mode", 0)

    /** Wechselt den Kompatibilitätsmodus und meldet die Maus neu an. */
    fun setMode(context: Context, mode: Int) {
        context.applicationContext.getSharedPreferences("hid", Context.MODE_PRIVATE)
            .edit().putInt("mode", mode).apply()
        log("Modus: ${MODES[mode]}")
        reinit(context)
    }

    private val _state = MutableStateFlow(HidState())
    val state: StateFlow<HidState> = _state.asStateFlow()

    private val executor = Executors.newSingleThreadExecutor()
    private var appContext: Context? = null
    private var adapter: BluetoothAdapter? = null
    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private var requestingProxy = false
    private var autoRegister = true
    private var reconnectAttempts = 0
    private var manualDisconnect = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun log(msg: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.GERMANY).format(java.util.Date())
        _state.update { it.copy(log = (it.log + "$t $msg").takeLast(14)) }
    }

    fun hasConnectPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    /** Idempotent: kann beliebig oft aufgerufen werden (z. B. in onResume). */
    @Synchronized
    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
        val ad = adapter
        if (ad == null) {
            _state.update { it.copy(error = "Dieses Gerät hat kein Bluetooth") }
            return
        }
        if (!hasConnectPermission(app)) {
            _state.update { it.copy(bluetoothOn = false, error = "Bluetooth-Berechtigung fehlt") }
            return
        }
        val on = ad.isEnabled
        if (_state.value.log.isEmpty()) log("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        _state.update { it.copy(bluetoothOn = on, error = if (on) null else "Bluetooth ist ausgeschaltet") }
        if (!on || hid != null || requestingProxy) return

        requestingProxy = true
        val ok = ad.getProfileProxy(app, profileListener, BluetoothProfile.HID_DEVICE)
        log("getProfileProxy(HID_DEVICE) -> $ok")
        if (!ok) {
            requestingProxy = false
            _state.update { it.copy(error = "Bluetooth-HID wird von diesem Gerät nicht unterstützt") }
        }
    }

    /** Setzt das HID-Profil komplett zurück und registriert die Maus neu. */
    @Synchronized
    fun reinit(context: Context) {
        log("reinit")
        hid?.let {
            try {
                it.unregisterApp()
                adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it)
            } catch (e: Exception) {
                // egal – wir bauen es gleich neu auf
            }
        }
        hid = null
        host = null
        requestingProxy = false
        _state.update { it.copy(registered = false, hostName = null, hostAddress = null, connecting = false) }
        init(context)
    }

    /**
     * Manche Bluetooth-Stacks (v. a. Samsung) bestätigen die Registrierung nur mit bestimmten
     * Parametern. Deshalb werden bei ausbleibender Antwort nacheinander drei Varianten probiert:
     *  0 = QoS gesetzt + Main-Executor, 1 = ohne QoS, 2 = QoS gesetzt + eigener Executor.
     */
    private fun registerWith(device: BluetoothHidDevice, variant: Int) {
        val unreg = try { device.unregisterApp() } catch (e: Exception) { false }
        log("unregisterApp -> $unreg")
        mainHandler.postDelayed({ doRegister(device, variant) }, 400)
    }

    private fun doRegister(device: BluetoothHidDevice, variant: Int) {
        if (hid !== device) return
        val ctx = appContext ?: return
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "Mouse Jiggler",
            "Bluetooth-Maus",
            "rknal",
            subclassFor(mode(ctx)),
            descriptorFor(mode(ctx)),
        )
        val qos = if (variant == 1) null else BluetoothHidDeviceAppQosSettings(
            BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
            800, 9, 0, 11250, BluetoothHidDeviceAppQosSettings.MAX,
        )
        val exec: Executor = if (variant == 2) executor else ContextCompat.getMainExecutor(ctx)
        val started = try {
            device.registerApp(sdp, qos, qos, exec, hidCallback)
        } catch (e: Exception) {
            log("registerApp Fehler: ${e.javaClass.simpleName}")
            false
        }
        log("registerApp(Variante $variant) -> $started")
        if (!started) _state.update { it.copy(error = "Registrierung als Maus fehlgeschlagen") }
        mainHandler.postDelayed({
            if (hid !== device || _state.value.registered) return@postDelayed
            if (variant < 2) {
                log("Keine Antwort – probiere Variante ${variant + 1}")
                registerWith(device, variant + 1)
            } else {
                log("Keine Registrierung – alle Varianten ohne Antwort")
            }
        }, 4000)
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            requestingProxy = false
            log("Profil-Proxy verbunden")
            val device = proxy as BluetoothHidDevice
            hid = device
            registerWith(device, 0)
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            log("Profil-Proxy getrennt")
            hid = null
            host = null
            requestingProxy = false
            _state.update { it.copy(registered = false, hostName = null, hostAddress = null, connecting = false) }
        }
    }

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            log("App-Status: registered=$registered")
            _state.update {
                it.copy(
                    registered = registered,
                    error = if (registered) null
                    else "Maus-Profil nicht aktiv – evtl. blockiert eine andere Bluetooth-App oder das Gerät unterstützt es nicht",
                )
            }
            if (registered) {
                reconnectLastHost()
            } else {
                // Registrierung verloren (z. B. Bluetooth aus/an): nach kurzer Pause neu anmelden
                val dev = hid
                if (dev != null && autoRegister) {
                    log("Registrierung verloren – melde neu an")
                    mainHandler.postDelayed({ if (hid === dev && !_state.value.registered) registerWith(dev, 0) }, 1500)
                }
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            if (device == null) return
            log("Verbindung ${nameOf(device)}: state=$state")
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host = device
                    reconnectAttempts = 0
                    manualDisconnect = false
                    rememberHost(device)
                    _state.update {
                        it.copy(hostName = nameOf(device), hostAddress = device.address, connecting = false, error = null)
                    }
                }
                BluetoothProfile.STATE_CONNECTING -> {
                    _state.update { it.copy(hostName = nameOf(device), connecting = true) }
                }
                BluetoothProfile.STATE_DISCONNECTED, BluetoothProfile.STATE_DISCONNECTING -> {
                    if (device.address == host?.address || device.address == _state.value.hostAddress) {
                        val lost = device
                        host = null
                        _state.update { it.copy(hostName = null, hostAddress = null, connecting = false) }
                        scheduleReconnect(lost)
                    }
                }
            }
        }
    }

    /** Versucht nach einem Verbindungsabbruch bis zu 5-mal (alle 10 s), den PC wieder zu erreichen. */
    private fun scheduleReconnect(device: BluetoothDevice) {
        if (!_state.value.registered || reconnectAttempts >= 5 || manualDisconnect) return
        reconnectAttempts++
        mainHandler.postDelayed({
            if (_state.value.registered && _state.value.hostAddress == null && !_state.value.connecting) {
                log("Wiederverbinden (Versuch $reconnectAttempts)")
                connect(device)
            }
        }, 10_000)
    }

    /** Verbindet sich mit einem bereits gekoppelten Gerät (z. B. dem PC). */
    fun connect(device: BluetoothDevice): Boolean {
        manualDisconnect = false
        val h = hid ?: return false
        if (!_state.value.registered) return false
        _state.update { it.copy(hostName = nameOf(device), connecting = true, error = null) }
        val ok = h.connect(device)
        log("connect(${nameOf(device)}) -> $ok")
        if (!ok) _state.update { it.copy(connecting = false, error = "Verbindung konnte nicht gestartet werden") }
        return ok
    }

    fun disconnect() {
        manualDisconnect = true
        val h = hid ?: return
        host?.let { h.disconnect(it) }
    }

    /** Sendet einen Maus-Bericht. Gibt false zurück, wenn kein Host verbunden ist oder das Senden scheitert. */
    fun sendMouse(buttons: Int, dx: Int, dy: Int, wheel: Int): Boolean {
        val h = hid ?: return false
        val target = host ?: return false
        val modeNow = appContext?.let { mode(it) } ?: 0
        val report = byteArrayOf(
            buttons.toByte(),
            dx.coerceIn(-127, 127).toByte(),
            dy.coerceIn(-127, 127).toByte(),
            wheel.coerceIn(-127, 127).toByte(),
        )
        return try {
            h.sendReport(target, reportIdFor(modeNow), report)
        } catch (e: SecurityException) {
            false
        }
    }

    fun bondedDevices(): List<BluetoothDevice> {
        val ctx = appContext ?: return emptyList()
        if (!hasConnectPermission(ctx)) return emptyList()
        return try {
            adapter?.bondedDevices?.sortedBy { nameOf(it).lowercase() } ?: emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }
    }

    private fun reconnectLastHost() {
        val ctx = appContext ?: return
        val last = ctx.getSharedPreferences("hid", Context.MODE_PRIVATE).getString("last_host", null) ?: return
        val device = bondedDevices().firstOrNull { it.address == last } ?: return
        if (_state.value.hostAddress == null) connect(device)
    }

    private fun rememberHost(device: BluetoothDevice) {
        appContext?.getSharedPreferences("hid", Context.MODE_PRIVATE)
            ?.edit()?.putString("last_host", device.address)?.apply()
    }

    private fun nameOf(device: BluetoothDevice): String =
        try { device.name ?: device.address } catch (e: SecurityException) { device.address }
}
