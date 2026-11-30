package de.rknal.mousejiggler

import android.content.Context

/** Bewegungsmuster, die der Jiggler ausführen kann. Alle enden wieder an der Startposition. */
enum class Pattern(val label: String, val description: String) {
    BACK_AND_FORTH("Hin und her", "Maus bewegt sich nach rechts und wieder zurück"),
    SQUARE("Quadrat", "Maus fährt ein kleines Quadrat ab"),
    CIRCLE("Kreis", "Maus fährt einen kleinen Kreis ab"),
    RANDOM("Zufall", "Maus bewegt sich an eine zufällige Stelle und zurück"),
    SCROLL("Scrollrad", "Scrollt einen Schritt hoch und wieder runter"),
}

data class JigglerSettings(
    val pattern: Pattern = Pattern.BACK_AND_FORTH,
    /** Pause zwischen zwei Bewegungen in Sekunden. */
    val intervalSec: Int = 30,
    /** Nur Anzeige: Intervall wird in Minuten statt Sekunden eingestellt. */
    val intervalInMinutes: Boolean = false,
    /** Wenn aktiv, wird das Intervall pro Durchlauf um bis zu ±40 % variiert. */
    val randomizeInterval: Boolean = true,
    /** Größe der Bewegung in Pixeln. */
    val distancePx: Int = 10,
    /** In wie vielen Einzelschritten eine Bewegung ausgeführt wird (mehr = flüssiger). */
    val stepsPerMove: Int = 8,
    /** Pause zwischen den Einzelschritten in Millisekunden. */
    val stepDelayMs: Int = 15,
    /** Automatisch stoppen nach X Minuten (0 = unbegrenzt). */
    val durationMin: Int = 0,
    /** Nur innerhalb eines Zeitfensters jigglen. */
    val scheduleEnabled: Boolean = false,
    val startHour: Int = 9,
    val endHour: Int = 17,
)

class SettingsRepo(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("jiggler_settings", Context.MODE_PRIVATE)

    fun load(): JigglerSettings {
        val d = JigglerSettings()
        return JigglerSettings(
            pattern = runCatching { Pattern.valueOf(prefs.getString("pattern", d.pattern.name)!!) }
                .getOrDefault(d.pattern),
            intervalSec = prefs.getInt("intervalSec", d.intervalSec),
            intervalInMinutes = prefs.getBoolean("intervalInMinutes", d.intervalInMinutes),
            randomizeInterval = prefs.getBoolean("randomizeInterval", d.randomizeInterval),
            distancePx = prefs.getInt("distancePx", d.distancePx),
            stepsPerMove = prefs.getInt("stepsPerMove", d.stepsPerMove),
            stepDelayMs = prefs.getInt("stepDelayMs", d.stepDelayMs),
            durationMin = prefs.getInt("durationMin", d.durationMin),
            scheduleEnabled = prefs.getBoolean("scheduleEnabled", d.scheduleEnabled),
            startHour = prefs.getInt("startHour", d.startHour),
            endHour = prefs.getInt("endHour", d.endHour),
        )
    }

    fun save(s: JigglerSettings) {
        prefs.edit()
            .putString("pattern", s.pattern.name)
            .putInt("intervalSec", s.intervalSec)
            .putBoolean("intervalInMinutes", s.intervalInMinutes)
            .putBoolean("randomizeInterval", s.randomizeInterval)
            .putInt("distancePx", s.distancePx)
            .putInt("stepsPerMove", s.stepsPerMove)
            .putInt("stepDelayMs", s.stepDelayMs)
            .putInt("durationMin", s.durationMin)
            .putBoolean("scheduleEnabled", s.scheduleEnabled)
            .putInt("startHour", s.startHour)
            .putInt("endHour", s.endHour)
            .apply()
    }
}
