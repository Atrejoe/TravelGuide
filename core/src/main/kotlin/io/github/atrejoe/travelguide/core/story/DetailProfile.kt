package io.github.atrejoe.travelguide.core.story

import io.github.atrejoe.travelguide.core.motion.TravelMode
import kotlin.math.pow

/**
 * How we tell stories at a given travel mode: the faster you go, the wider we look and the more
 * we favour big features (towns, rivers, mountains) over individual buildings, with shorter stories
 * so we finish before the place is behind you.
 */
data class DetailProfile(
    /** Wikipedia geosearch radius (the API caps it at 10 km). */
    val searchRadiusM: Int,
    /** How far ahead (in time) we predict the route. */
    val lookaheadSeconds: Int,
    /**
     * Maximum number of article sentences in one story: enough to tell a story rather than a
     * summary of one (issue #78), short enough to finish before the place is behind you.
     */
    val maxSentences: Int,
    /** Minimum silence between two stories. */
    val minGapSeconds: Int,
    /** Distance from the path at which interest has dropped to half. */
    val visibilityM: Double,
    /** Stories scoring below this are skipped; silence beats filler. */
    val minScore: Double,
    private val typeWeights: Map<PoiType, Double> = emptyMap(),
    /**
     * How long before we reach a place its story should start: 0 tells it as soon as it comes
     * up; in the car a story is best told while the place still lies ahead, not as it slips past.
     */
    val leadSeconds: Int = 0,
    /**
     * Whether to look on past the end of the road we know (roads are fetched a few kilometres
     * around us), straight on along the way we're heading, for places further ahead.
     */
    val beyondKnownRoad: Boolean = false,
) {
    fun typeWeight(type: PoiType): Double = typeWeights[type] ?: 1.0

    /**
     * This profile in the car (Android Auto): looking twice as far along the way ahead, and
     * timing stories to start [CAR_LEAD_SECONDS] before the place rather than beside it. Only
     * driving changes; any other mode is returned as it is.
     */
    fun inCar(mode: TravelMode): DetailProfile {
        if (mode != TravelMode.DRIVING) return this
        return copy(
            lookaheadSeconds = lookaheadSeconds * 2,
            leadSeconds = CAR_LEAD_SECONDS,
            beyondKnownRoad = true,
        )
    }

    /**
     * This profile looking [level] steps further afield (issue #64): each step searches
     * [WIDEN_FACTOR] times wider, up to what Wikipedia allows, and counts places that much further
     * from the route as worth a story.
     */
    fun widened(level: Int): DetailProfile {
        if (level <= 0) return this
        val factor = WIDEN_FACTOR.pow(level)
        return copy(
            searchRadiusM = (searchRadiusM * factor).toInt().coerceAtMost(MAX_SEARCH_RADIUS_M),
            visibilityM = visibilityM * factor,
        )
    }

    companion object {
        const val WIDEN_FACTOR = 3.0

        /** Wikipedia's geosearch radius limit. */
        const val MAX_SEARCH_RADIUS_M = 10_000

        /** In the car, a story ideally starts this long before we reach its place. */
        const val CAR_LEAD_SECONDS = 60

        /** The profile for [mode], looking further ahead [inCar] (Android Auto) when driving. */
        fun forMode(mode: TravelMode, inCar: Boolean): DetailProfile =
            forMode(mode).let { if (inCar) it.inCar(mode) else it }

        fun forMode(mode: TravelMode): DetailProfile = when (mode) {
            TravelMode.STATIONARY -> DetailProfile(
                searchRadiusM = 1_000, lookaheadSeconds = 0, maxSentences = 9, minGapSeconds = 60,
                visibilityM = 400.0, minScore = 0.15,
            )
            TravelMode.WALKING -> DetailProfile(
                searchRadiusM = 1_000, lookaheadSeconds = 120, maxSentences = 9, minGapSeconds = 30,
                visibilityM = 250.0, minScore = 0.12,
                typeWeights = mapOf(PoiType.REGION to 0.6, PoiType.COUNTRY to 0.4),
            )
            TravelMode.CYCLING -> DetailProfile(
                searchRadiusM = 2_500, lookaheadSeconds = 180, maxSentences = 8, minGapSeconds = 30,
                visibilityM = 600.0, minScore = 0.12,
                typeWeights = mapOf(PoiType.EDUCATION to 0.6, PoiType.RAILWAY_STATION to 0.6),
            )
            TravelMode.DRIVING -> DetailProfile(
                searchRadiusM = 10_000, lookaheadSeconds = 300, maxSentences = 7, minGapSeconds = 45,
                visibilityM = 2_500.0, minScore = 0.1,
                typeWeights = mapOf(
                    PoiType.BUILDING to 0.25, PoiType.EDUCATION to 0.2, PoiType.RAILWAY_STATION to 0.2,
                    PoiType.LANDMARK to 0.6, PoiType.UNKNOWN to 0.5,
                ),
            )
            TravelMode.TRAIN -> DetailProfile(
                searchRadiusM = 10_000, lookaheadSeconds = 300, maxSentences = 6, minGapSeconds = 60,
                visibilityM = 3_500.0, minScore = 0.1,
                typeWeights = mapOf(
                    PoiType.BUILDING to 0.15, PoiType.EDUCATION to 0.1, PoiType.RAILWAY_STATION to 0.3,
                    PoiType.LANDMARK to 0.5, PoiType.UNKNOWN to 0.4,
                ),
            )
            TravelMode.FLYING -> DetailProfile(
                searchRadiusM = 10_000, lookaheadSeconds = 600, maxSentences = 4, minGapSeconds = 120,
                visibilityM = 15_000.0, minScore = 0.1,
                typeWeights = mapOf(
                    PoiType.BUILDING to 0.0, PoiType.EDUCATION to 0.0, PoiType.RAILWAY_STATION to 0.0,
                    PoiType.LANDMARK to 0.2, PoiType.UNKNOWN to 0.2, PoiType.AIRPORT to 0.5,
                ),
            )
        }
    }
}
