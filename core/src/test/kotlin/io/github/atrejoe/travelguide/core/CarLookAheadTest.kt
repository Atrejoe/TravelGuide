package io.github.atrejoe.travelguide.core

import io.github.atrejoe.travelguide.core.geo.GeoMath
import io.github.atrejoe.travelguide.core.geo.GeoPoint
import io.github.atrejoe.travelguide.core.geo.LocationFix
import io.github.atrejoe.travelguide.core.guide.GuideEngine
import io.github.atrejoe.travelguide.core.motion.TravelMode
import io.github.atrejoe.travelguide.core.route.PathSource
import io.github.atrejoe.travelguide.core.route.PredictedPath
import io.github.atrejoe.travelguide.core.story.DetailProfile
import io.github.atrejoe.travelguide.core.story.Poi
import io.github.atrejoe.travelguide.core.story.PoiType
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** In the car (Android Auto) the guide looks further along the way ahead. */
class CarLookAheadTest {
    private val start = GeoPoint(52.0, 5.0)
    private val longText = "This is an interesting place with a long history. ".repeat(20)

    private fun poi(id: Long, title: String, point: GeoPoint) =
        Poi(id, title, point, PoiType.LANDMARK, extract = longText)

    /** Drives north at [speedMps] for [seconds], one fix per second; returns the time and place reached. */
    private fun GuideEngine.drive(speedMps: Double, seconds: Int): Pair<Long, GeoPoint> {
        for (s in 0..seconds) {
            onLocation(LocationFix(GeoMath.destination(start, 0.0, speedMps * s), s * 1000L, speedMps))
        }
        return seconds * 1000L to GeoMath.destination(start, 0.0, speedMps * seconds)
    }

    @Test
    fun `the car profile looks twice as far ahead, only when driving`() {
        val driving = DetailProfile.forMode(TravelMode.DRIVING)
        val car = DetailProfile.forMode(TravelMode.DRIVING, inCar = true)
        assertEquals(driving.lookaheadSeconds * 2, car.lookaheadSeconds)
        assertEquals(DetailProfile.CAR_LEAD_SECONDS, car.leadSeconds)
        assertTrue(car.beyondKnownRoad)
        assertEquals(0, driving.leadSeconds)
        assertFalse(driving.beyondKnownRoad)
        // Widening further afield keeps looking ahead.
        assertEquals(car.leadSeconds, car.widened(1).leadSeconds)

        for (mode in TravelMode.entries.filter { it != TravelMode.DRIVING }) {
            assertEquals(DetailProfile.forMode(mode), DetailProfile.forMode(mode, inCar = true), "$mode")
        }
    }

    @Test
    fun `a path is carried on straight past its end`() {
        val a = start
        val b = GeoMath.destination(a, 0.0, 1_000.0)
        val path = PredictedPath(listOf(a, b), PathSource.ROAD)

        val longer = path.extendedTo(3_000.0)
        assertEquals(3_000.0, longer.lengthM, 1.0)
        assertEquals(PathSource.ROAD, longer.source)
        assertEquals(0.0, GeoMath.distance(GeoMath.destination(a, 0.0, 3_000.0), longer.end), 1.0)

        assertSame(path, path.extendedTo(500.0), "already long enough")
        val still = PredictedPath(listOf(a))
        assertSame(still, still.extendedTo(3_000.0), "no direction to carry on in")
    }

    @Test
    fun `in the car the story is of the place ahead, not the one slipping past`() = runTest {
        // Where 30 s of driving north at 25 m/s gets us.
        val here = GeoMath.destination(start, 0.0, 750.0)
        // Alike but for where they are: one beside us now, one on the road 100 s ahead.
        val beside = poi(1, "Place Beside", GeoMath.destination(GeoMath.destination(here, 0.0, 100.0), 270.0, 300.0))
        val ahead = poi(2, "Place Ahead", GeoMath.destination(here, 0.0, 2_500.0))

        suspend fun firstStory(inCar: Boolean): String {
            val engine = GuideEngine({ _, _ -> listOf(beside, ahead) }, random = Random(1))
            engine.inCar = inCar
            val (now, reached) = engine.drive(speedMps = 25.0, seconds = 30)
            assertEquals(0.0, GeoMath.distance(here, reached), 1.0)
            assertEquals(TravelMode.DRIVING, engine.motion.state!!.mode)
            assertTrue(engine.refreshIfNeeded(now))
            return assertNotNull(engine.nextNarration(now)).poi.title
        }

        assertEquals("Place Beside", firstStory(inCar = false))
        assertEquals("Place Ahead", firstStory(inCar = true))
    }
}
