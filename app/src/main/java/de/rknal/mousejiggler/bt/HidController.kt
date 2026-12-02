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

    // Maus mit 3 Tasten, relativer X/Y-Bewegung und Scrollrad. Bericht: [Tasten, dx, dy, wheel]
    private val DESCRIPTOR = byteArrayOf(
        0x05, 0x01,             // Usage Page (Generic Desktop)
        0x09, 0x02,             // Usage (Mouse)
        0xA1.toByte(), 0x01,    // Collection (Application)
        0x09, 0x01,             //   Usage (Pointer)
        0xA1.toByte(), 0x00,    //   Collection (Physical)
        0x05, 0x09,             //     Usage Page (Buttons)
        0x19, 0x01,             //     Usage Minimum (1)
        0x29, 0x03,             //     Usage Maximum (3)
        0x15, 0x00,             //     Logical Minimum (0)
        0x25, 0x01,             //     Logical Maximum (1)
        0x95.toByte(), 0x03,    //     Report Count (3)
        0x75, 0x01,             //     Report Size (1)
        0x81.toByte(), 0x02,    //     Input (Data, Var, Abs)
        0x95.toByte(), 0x01,    //     Report Count (1)
        0x75, 0x05,             //     Report Size (5)
        0x81.toByte(), 0x03,    //     Input (Const) - Padding
        0x05, 0x01,             //     Usage Page (Generic Desktop)
        0x09, 0x30,             //     Usage (X)
        0x09, 0x31,             //     Usage (Y)
        0x09, 0x38,             //     Usage (Wheel)
        0x15, 0x81.toByte(),    //     Logical Minimum (-127)
        0x25, 0x7F,             //     Logical Maximum (127)
        0x75, 0x08,             //     Report Size (8)
        0x95.toByte(), 0x03,    //     Report Count (3)
        0x81.toByte(), 0x06,    //     Input (Data, Var, Rel)
        0xC0.toByte(),          //   End Collection
        0xC0.toByte(),          // End Collection
    )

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
            BluetoothHidDevice.SUBCLASS1_MOUSE,
            DESCRIPTOR,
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
        val report = byteArrayOf(
            buttons.toByte(),
            dx.coerceIn(-127, 127).toByte(),
            dy.coerceIn(-127, 127).toByte(),
            wheel.coerceIn(-127, 127).toByte(),
        )
        return try {
            h.sendReport(target, 0, report)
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
