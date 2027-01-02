package com.mejdi14.kmp_ar_playground

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.*

class SiteSurveyTest {
    companion object {
        private const val EYE = 36.0
        // Tracing the street takes most of the time, so tests share one survey. It is immutable.
        internal val town by lazy { Street(EYE, listOf(Street.TOWER, Street.SCHOOL)).survey() }
    }

    private fun near(expected: Double, actual: Double, share: Double, what: String) =
        assertTrue(abs(actual - expected) <= share * expected, "$what is $actual, not $expected")

    private fun distance(p: PlanPoint, f: Street.Facade): Double {
        val dx = f.x1 - f.x0
        val dz = f.z1 - f.z0
        val t = (((p.x - f.x0) * dx + (p.z - f.z0) * dz) / (f.length * f.length)).coerceIn(0.0, 1.0)
        return hypot(p.x - f.x0 - t * dx, p.z - f.z0 - t * dz)
    }

    @Test
    fun measuresBothBuildingsAndNothingElse() {
        val m = town.measure(null)
        assertEquals(SurveyScale.WINDOW_ROWS, m.scale)
        near(EYE, m.eye, .12, "Eye height")
        assertEquals(2, m.walls.size, "Walls ${town.walls}")
        val tower = m.walls.maxBy { it.height }
        val school = m.walls.minBy { it.height }
        near(Street.TOWER.height, tower.height, .15, "Tower height")
        near(Street.TOWER.length, tower.width, .15, "Tower width")
        near(150.0, tower.left.range, .15, "Tower distance")
        near(Street.SCHOOL.height, school.height, .2, "School height")
        near(Street.SCHOOL.length, school.width, .2, "School width")
        assertTrue(tower.storeys in 19..21, "Storeys ${tower.storeys}")
    }

    @Test
    fun aFloorNumberReplacesTheEstimate() {
        val m = town.measure(12)
        assertEquals(SurveyScale.FLOOR, m.scale)
        assertEquals(12 * 2.7 + 1.5, m.eye, 1e-9)
        val before = town.measure(null)
        val scale = m.eye / before.eye
        assertEquals(before.walls[0].height * scale, m.walls[0].height, 1e-6)
        assertEquals(before.walls[0].width * scale, m.walls[0].width, 1e-6)
    }

    /**
     * From a real recording: the roofline of a terrace, the edge of a flat roof in front of it as a foot,
     * and a tree on either side made one box that was no building at all.
     */
    @Test
    fun piecesOfDifferentThingsAreNotABuilding() {
        fun plain(x0: Double, x1: Double, z: Double, height: Double, wall: Double) = Street.Facade(x0, z, x1, z, height, 1e3, 1e3, wall)
        val scene = Street(EYE, listOf(
            Street.Facade(-22.0, -165.0, 22.0, -165.0, 11.0, 11.0, 5.0, 205.0),
            plain(-40.0, 40.0, -150.0, 6.0, 120.0),
            plain(-26.0, -13.0, -155.0, 12.7, 45.0), plain(13.0, 26.0, -155.0, 12.7, 45.0),
        ))
        assertEquals(emptyList(), scene.survey().walls)
    }

    @Test
    fun theSpotIsOnTheNearLawnAndNotOnTheRoadOrAcrossIt() {
        val m = town.measure(null)
        val spot = assertNotNull(town.spot(m, Street.camera(.1)))
        // Everything is measured in units of the eye height, so compare it at the true scale.
        val k = EYE / m.eye
        val center = PlanPoint(spot.center.x * k, spot.center.z * k)
        assertTrue(center in Street.YARD, "Spot $center")
        assertTrue(Street.YARD.room(center) > .95 * spot.clear * k / 2, "The circle leaves the lawn")
        assertTrue(spot.clear * k in 11.0..18.5, "Clear ${spot.clear * k}")
    }

    @Test
    fun aBenchOnTheLawnIsNotCoveredByTheCircle() {
        val bench = Street.Patch(-1.5, -66.0, 3.0, -63.0)
        val survey = Street(EYE, listOf(Street.TOWER, Street.SCHOOL), lawns = listOf(Street.YARD), things = listOf(bench)).survey()
        val m = survey.measure(null)
        val k = EYE / m.eye
        val spot = assertNotNull(survey.spot(m, Street.camera(.1)))
        val x = spot.center.x * k
        val z = spot.center.z * k
        val away = hypot(x - x.coerceIn(bench.x0, bench.x1), z - z.coerceIn(bench.z0, bench.z1))
        assertTrue(away > .9 * spot.clear * k / 2, "The bench is $away m from the middle of a ${spot.clear * k} m circle")
    }

    /** From a real recording: a bare tree over grass is still green on average. */
    @Test
    fun grassUnderBareBranchesIsNotOpen() {
        val buildings = listOf(Street.TOWER, Street.SCHOOL)
        val survey = Street(EYE, buildings, lawns = listOf(Street.YARD), brush = listOf(Street.YARD)).survey()
        assertNull(survey.spot(survey.measure(null), Street.camera(.1)))
    }

    @Test
    fun evenGroundWithoutGrassIsNotOffered() {
        val buildings = listOf(Street.TOWER, Street.SCHOOL)
        for (survey in listOf(Street(EYE, buildings, lawns = emptyList()).survey(), Street(EYE, buildings).survey(color = false))) {
            val m = survey.measure(null)
            assertEquals(2, m.walls.size)
            assertNull(survey.spot(m, Street.camera(.1)))
        }
    }

    @Test
    fun aClearSpotIsClearOfTheRealBuildings() {
        val m = town.measure(12)
        val spot = assertNotNull(town.spot(m, Street.camera(.1)))
        assertTrue(spot.clear >= spot.diameter)
        for (f in listOf(Street.TOWER, Street.SCHOOL)) {
            assertTrue(distance(spot.center, f) > .45 * spot.diameter, "Too close to a building")
        }
        // Neither behind a building nor inside one.
        assertTrue(m.walls.none { it.hides(spot.center) })
        assertTrue(town.open(spot.center, m))
        val school = m.walls.minBy { it.height }
        val behind = school.left.mix(school.right, .5).let { PlanPoint(it.x * 1.2, it.z * 1.2) }
        assertFalse(town.open(behind, m))
    }

    @Test
    fun emptyGroundHasNoBuildingsNoScaleAndNoClearSpot() {
        val survey = Street(EYE, emptyList()).survey(7)
        val m = survey.measure(null)
        assertEquals(emptyList(), m.walls)
        assertEquals(SurveyScale.ASSUMED, m.scale)
        assertEquals(SpherePlacement.EYE_HEIGHT_METERS, m.eye)
        assertNull(survey.spot(m, Street.camera(0.0)))
        assertFalse(survey.dark)
    }

    @Test
    fun reportsDarknessInsteadOfGuessing() {
        val survey = Street(EYE, listOf(Street.TOWER), bar = false, light = .03).survey(5)
        assertTrue(survey.dark)
        assertEquals(emptyList(), survey.walls)
    }

    @Test
    fun aPhoneThatStaysPutAddsNoEvidence() {
        val surveyor = SiteSurveyor()
        val camera = Street.camera(0.0)
        val image = Street(EYE, listOf(Street.TOWER)).image(camera)
        assertTrue(surveyor.needs(camera))
        assertEquals(1, surveyor.survey(image, Street.WIDTH, Street.HEIGHT, camera)?.samples)
        assertFalse(surveyor.needs(Street.camera(.002)))
        assertNull(surveyor.survey(image, Street.WIDTH, Street.HEIGHT, Street.camera(.002)))
        assertNull(surveyor.survey(ByteArray(9), Street.WIDTH, Street.HEIGHT, Street.camera(.1)))
        assertTrue(surveyor.needs(Street.camera(.02)))
    }
}
