package de.rknal.mousejiggler

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import de.rknal.mousejiggler.bt.HidController
import de.rknal.mousejiggler.service.JigglerService
import de.rknal.mousejiggler.service.JigglerState
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private val resumeTick = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HidController.init(applicationContext)
        setContent {
            JigglerTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    MainScreen(resumeTick.intValue)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        HidController.init(applicationContext)
        resumeTick.intValue++
    }
}

@Composable
private fun JigglerTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val dark = isSystemInDarkTheme()
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

private fun requiredPermissions(): Array<String> {
    val list = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) list += Manifest.permission.BLUETOOTH_CONNECT
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) list += Manifest.permission.POST_NOTIFICATIONS
    return list.toTypedArray()
}

private fun formatDuration(totalSec: Int): String {
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

@Composable
private fun MainScreen(resumeTick: Int) {
    val ctx = LocalContext.current
    val repo = remember { SettingsRepo(ctx) }
    var settings by remember { mutableStateOf(repo.load()) }
    fun update(new: JigglerSettings) {
        settings = new
        repo.save(new)
    }

    val hid by HidController.state.collectAsState()
    val jiggler by JigglerState.status.collectAsState()
    var refresh by remember { mutableIntStateOf(0) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        HidController.init(ctx.applicationContext)
        refresh++
    }
    LaunchedEffect(Unit) {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(ctx, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    val devices: List<BluetoothDevice> = remember(hid, resumeTick, refresh) { HidController.bondedDevices() }

    Column(
        modifier = Modifier
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Mouse Jiggler", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)

        // ------------------------------------------------ Start / Stop
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (jiggler.running) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (jiggler.running) "Läuft" else "Gestoppt",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                if (jiggler.running) {
                    Text(jiggler.message)
                    jiggler.nextInSec?.let { Text("Nächste Bewegung in $it s") }
                    jiggler.remainingSec?.let { Text("Stoppt automatisch in ${formatDuration(it)}") }
                    Text("Bewegungen bisher: ${jiggler.moveCount}")
                } else {
                    Text(
                        if (hid.connected) "Bereit – mit ${hid.hostName} verbunden"
                        else "Zuerst unten ein Gerät verbinden"
                    )
                }
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    colors = if (jiggler.running) ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    ) else ButtonDefaults.buttonColors(),
                    onClick = {
                        if (jiggler.running) {
                            ctx.startService(
                                Intent(ctx, JigglerService::class.java).setAction(JigglerService.ACTION_STOP)
                            )
                        } else {
                            ContextCompat.startForegroundService(ctx, JigglerService.startIntent(ctx))
                        }
                    },
                ) { Text(if (jiggler.running) "Stoppen" else "Starten") }
            }
        }

        // ------------------------------------------------ Bluetooth
        SectionCard("Bluetooth-Verbindung") {
            val status = when {
                hid.error != null -> hid.error!!
                hid.connecting -> "Verbinde mit ${hid.hostName} …"
                hid.connected -> "Verbunden mit ${hid.hostName}"
                hid.registered -> "Bereit – noch kein Gerät verbunden"
                else -> "Initialisiere …"
            }
            Text(status, fontWeight = FontWeight.Medium)
            if (hid.log.isNotEmpty()) {
                Text(
                    "Diagnose:\n" + hid.log.joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                )
            }

            if (!hid.bluetoothOn && HidController.hasConnectPermission(ctx)) {
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { ctx.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) },
                ) { Text("Bluetooth einschalten") }
            }
            if (!HidController.hasConnectPermission(ctx)) {
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { permissionLauncher.launch(requiredPermissions()) },
                ) { Text("Berechtigung erteilen") }
            }

            if (!hid.registered && hid.error == null) {
                Text(
                    "Warte, bis oben „Bereit“ steht, bevor du am PC koppelst – sonst erkennt Windows das Handy nur als Telefon.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Text(
                "Neuer Computer: Alte Kopplung am PC und Handy löschen, hier „Sichtbar machen“ tippen und das Handy am PC neu koppeln. " +
                    "Bereits gekoppelte Geräte kannst du unten antippen.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    ctx.startActivity(
                        Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                            .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
                    )
                }) { Text("Sichtbar machen") }
                OutlinedButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }) {
                    Text("BT-Einstellungen")
                }
            }

            if (hid.connected || hid.connecting) {
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { HidController.disconnect() },
                ) { Text("Trennen") }
            }

            Text("Kompatibilität (falls Windows nur „Telefon“ zeigt)", style = MaterialTheme.typography.titleSmall)
            var modeSel by remember(refresh) { mutableIntStateOf(HidController.mode(ctx)) }
            HidController.MODES.forEachIndexed { i, label ->
                Row(
                    modifier = Modifier.fillMaxWidth().clickable {
                        modeSel = i
                        HidController.setMode(ctx, i)
                        Toast.makeText(ctx, "Modus gewechselt – Kopplung am PC und Handy löschen und neu koppeln", Toast.LENGTH_LONG).show()
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = modeSel == i, onClick = null)
                    Text(label, modifier = Modifier.padding(start = 8.dp))
                }
            }
            Text(
                "Nach jedem Moduswechsel: Handy am PC entfernen, am Handy den PC vergessen, auf „Bereit“ warten, neu koppeln.",
                style = MaterialTheme.typography.bodySmall,
            )

            Text("Gekoppelte Geräte", style = MaterialTheme.typography.titleSmall)
            if (devices.isEmpty()) {
                Text("Keine gekoppelten Geräte gefunden.", style = MaterialTheme.typography.bodySmall)
            }
            devices.forEach { d ->
                val name = try { d.name ?: d.address } catch (e: SecurityException) { d.address }
                val isCurrent = hid.hostAddress == d.address
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(name, modifier = Modifier.weight(1f).padding(end = 8.dp))
                    if (isCurrent) {
                        Text(
                            "verbunden",
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    } else {
                        Button(onClick = {
                            if (!hid.registered) {
                                HidController.reinit(ctx.applicationContext)
                                Toast.makeText(
                                    ctx,
                                    "Maus-Profil wird neu gestartet – bitte in 2 Sekunden nochmal tippen",
                                    Toast.LENGTH_LONG,
                                ).show()
                            } else if (!HidController.connect(d)) {
                                Toast.makeText(ctx, "Verbindung konnte nicht gestartet werden", Toast.LENGTH_LONG).show()
                            }
                        }) { Text("Verbinden") }
                    }
                }
            }
            TextButton(onClick = { refresh++ }) { Text("Liste aktualisieren") }
        }

        // ------------------------------------------------ Bewegungsmuster
        SectionCard("Bewegungsmuster") {
            Pattern.values().forEach { p ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { update(settings.copy(pattern = p)) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = settings.pattern == p, onClick = { update(settings.copy(pattern = p)) })
                    Column {
                        Text(p.label, fontWeight = FontWeight.Medium)
                        Text(p.description, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        // ------------------------------------------------ Timing
        SectionCard("Zeitverhalten") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (settings.intervalInMinutes) {
                    OutlinedButton(onClick = {
                        update(settings.copy(intervalInMinutes = false, intervalSec = settings.intervalSec.coerceAtMost(300)))
                    }) { Text("Sekunden") }
                    Button(onClick = {}) { Text("Minuten") }
                } else {
                    Button(onClick = {}) { Text("Sekunden") }
                    OutlinedButton(onClick = {
                        update(settings.copy(intervalInMinutes = true, intervalSec = (settings.intervalSec / 60).coerceAtLeast(1) * 60))
                    }) { Text("Minuten") }
                }
            }
            if (settings.intervalInMinutes) {
                val minutes = (settings.intervalSec / 60).coerceAtLeast(1)
                LabeledSlider(
                    "Intervall (Bewegung alle …)", "$minutes min",
                    minutes.toFloat(), 1f..120f,
                ) { update(settings.copy(intervalSec = it.roundToInt() * 60)) }
            } else {
                LabeledSlider(
                    "Intervall (Bewegung alle …)", "${settings.intervalSec} s",
                    settings.intervalSec.toFloat(), 1f..300f,
                ) { update(settings.copy(intervalSec = it.roundToInt())) }
            }

            SwitchRow("Intervall zufällig variieren (±40 %)", settings.randomizeInterval) {
                update(settings.copy(randomizeInterval = it))
            }

            LabeledSlider(
                "Automatisch stoppen nach",
                if (settings.durationMin == 0) "nie" else "${settings.durationMin} min",
                settings.durationMin.toFloat(), 0f..480f,
            ) { update(settings.copy(durationMin = (it / 5).roundToInt() * 5)) }
            Text("Gilt ab dem nächsten Start.", style = MaterialTheme.typography.bodySmall)
        }

        // ------------------------------------------------ Bewegung
        if (settings.pattern != Pattern.SCROLL) {
            SectionCard("Bewegung") {
                LabeledSlider(
                    "Distanz", "${settings.distancePx} px",
                    settings.distancePx.toFloat(), 1f..100f,
                ) { update(settings.copy(distancePx = it.roundToInt())) }

                LabeledSlider(
                    "Schritte pro Bewegung", "${settings.stepsPerMove}",
                    settings.stepsPerMove.toFloat(), 1f..40f,
                ) { update(settings.copy(stepsPerMove = it.roundToInt())) }

                LabeledSlider(
                    "Pause zwischen Schritten", "${settings.stepDelayMs} ms",
                    settings.stepDelayMs.toFloat(), 1f..100f,
                ) { update(settings.copy(stepDelayMs = it.roundToInt())) }
            }
        }

        // ------------------------------------------------ Zeitplan
        SectionCard("Zeitplan") {
            SwitchRow("Nur zu bestimmten Uhrzeiten aktiv", settings.scheduleEnabled) {
                update(settings.copy(scheduleEnabled = it))
            }
            if (settings.scheduleEnabled) {
                LabeledSlider(
                    "Von", "${settings.startHour}:00 Uhr",
                    settings.startHour.toFloat(), 0f..23f, steps = 22,
                ) { update(settings.copy(startHour = it.roundToInt())) }
                LabeledSlider(
                    "Bis", "${settings.endHour}:00 Uhr",
                    settings.endHour.toFloat(), 0f..24f, steps = 23,
                ) { update(settings.copy(endHour = it.roundToInt())) }
            }
        }

        Text(
            "Änderungen gelten sofort, auch während der Jiggler läuft.",
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onChange: (Float) -> Unit,
) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label)
            Text(valueText, fontWeight = FontWeight.Medium)
        }
        Slider(value = value, onValueChange = onChange, valueRange = range, steps = steps)
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, modifier = Modifier.weight(1f).padding(end = 8.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
