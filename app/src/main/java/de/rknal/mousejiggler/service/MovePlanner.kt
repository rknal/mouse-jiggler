package de.rknal.mousejiggler.service

import de.rknal.mousejiggler.Pattern
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** Eine Zielposition relativ zum Startpunkt. */
data class Point(val x: Int, val y: Int)

/**
 * Berechnet die Wegpunkte eines Musters. Der letzte Punkt ist immer (0, 0),
 * die Maus landet also exakt wieder dort, wo sie gestartet ist.
 */
object MovePlanner {

    fun waypoints(pattern: Pattern, d: Int, random: Random = Random.Default): List<Point> = when (pattern) {
        Pattern.BACK_AND_FORTH -> listOf(Point(d, 0), Point(0, 0))
        Pattern.SQUARE -> listOf(Point(d, 0), Point(d, d), Point(0, d), Point(0, 0))
        Pattern.CIRCLE -> {
            val n = 16
            (1..n).map { k ->
                val t = 2 * PI * k / n
                Point((d * sin(t)).roundToInt(), (d * (1 - cos(t))).roundToInt())
            }.dropLast(1) + Point(0, 0)
        }
        Pattern.RANDOM -> {
            var x: Int
            var y: Int
            do {
                x = random.nextInt(-d, d + 1)
                y = random.nextInt(-d, d + 1)
            } while (x == 0 && y == 0)
            listOf(Point(x, y), Point(0, 0))
        }
        Pattern.SCROLL -> emptyList()
    }
}
