package com.mejdi14.kmp_ar_playground

import kotlin.math.*
import kotlin.test.*

class BlueprintScanTest {
    private val town get() = SiteSurveyTest.town

    /** The portrait display, looking the same way as the survey. */
    private fun display(yaw: Double = 0.0, x: Double = 0.0): PlacementCamera {
        val pitch = -14 * PI / 360
        return PlacementCamera.create(
            WorldPoint.create(x, 0.0, 0.0)!!,
            cos(yaw / 2) * sin(pitch), sin(yaw / 2) * cos(pitch), -sin(yaw / 2) * sin(pitch), cos(yaw / 2) * cos(pitch),
            1179.0, 2556.0, 2.4, 2.4 * 1179 / 2556, 0.0, 0.0, .5, 3000.0,
        )!!
    }

    private fun BlueprintScan.run(until: Double, from: Double = 0.0, camera: PlacementCamera = display(), still: Boolean = false): BlueprintFrame {
        var frame = advance(camera, from, still)
        var t = from
        while (t < until) { t += .1; frame = advance(camera, t, still) }
        return frame
    }

    private fun offered(still: Boolean = false): Pair<BlueprintScan, BlueprintFrame> {
        val scan = BlueprintScan()
        scan.advance(display(), 0.0, still)
        scan.accept(town)
        return scan to scan.run(9.0, .1, still = still)
    }

    @Test
    fun followsTheBlueprintOrder() {
        val scan = BlueprintScan()
        assertEquals(BlueprintPhase.SCANNING, scan.advance(display(), 0.0, false).phase)
        assertTrue(scan.wantsImages)
        val empty = scan.advance(display(), .5, false)
        assertEquals(0, empty.lines.size, "Nothing is measured yet")
        assertEquals("", empty.readout)
        scan.accept(town)
        val phases = mutableListOf<BlueprintPhase>()
        var roof = Float.MAX_VALUE
        var t = .6
        while (t < 9) {
            val frame = scan.advance(display(), t, false)
            if (phases.lastOrNull() != frame.phase) phases += frame.phase
            if (frame.phase == BlueprintPhase.SCANNING) {
                assertFalse("lawn" in frame.readout, "Nothing is open before the ground was searched")
                if (frame.panels.isNotEmpty()) {
                    assertTrue(frame.panels[5] <= roof + .01f, "Walls rise from the ground")
                    roof = frame.panels[5]
                }
            }
            t += .1
        }
        assertEquals(listOf(BlueprintPhase.SCANNING, BlueprintPhase.SEARCHING, BlueprintPhase.CHOOSING), phases)
        assertFalse(scan.wantsImages)
        val frame = scan.advance(display(), 9.1, false)
        assertEquals("Tap the ground", frame.status)
        assertTrue(frame.offersSpot)
        assertTrue("of open lawn ≥" in frame.readout, frame.readout)
        assertTrue(frame.basis.startsWith("Estimated"))
        assertEquals(0, frame.lines.size % 12)
        assertEquals(0, frame.panels.size % 12)
        assertTrue(frame.lines.all { it.isFinite() } && frame.panels.all { it.isFinite() })
        assertFalse(frame.showBuilding)

        val spot = assertNotNull(scan.takeOffer(9.2))
        val early = scan.advance(display(), 9.3, false)
        assertEquals(BlueprintPhase.REVEALING, early.phase)
        assertFalse(early.showBuilding)
        val late = scan.advance(display(), 10.6, false)
        assertTrue(late.showBuilding)
        assertTrue(late.uniforms[2] < early.uniforms[2], "The picture returns to normal")
        assertEquals(display().projectSphere(spot)!!.center.xPixels, late.uniforms[4].toDouble(), .1)
        assertTrue(late.status.startsWith("Locked · ") && late.status.endsWith(" m away"))
        val done = scan.run(13.6, 10.7)
        assertEquals(BlueprintPhase.FINISHED, done.phase)
        assertEquals(0, done.lines.size)
        assertTrue(done.uniforms.all { it == 0f })
    }

    @Test
    fun theOfferStandsOnTheGroundClearOfBuildings() {
        val (scan, _) = offered()
        val spot = assertNotNull(scan.takeOffer(9.1))
        val p = spot.parameters
        assertEquals(-scan.eyeHeightMeters, spot.center.yMeters - p.elevationOffsetMeters, 1e-6)
        val m = town.measure(null)
        val plan = PlanPoint(spot.center.xMeters - town.origin.xMeters, spot.center.zMeters - town.origin.zMeters)
        assertTrue(town.clearance(plan, m) >= BuildingGap.needed(p.diameterMeters) - 1e-6)
        assertNull(scan.takeOffer(9.2), "One tap, one sphere")
    }

    @Test
    fun lightReceiversShareTheOfferedSpheresFloorAndOrientation() {
        val (scan, _) = offered()
        val spot = assertNotNull(scan.takeOffer(9.1))
        val scene = NightSphereExperience()
        scene.updateTracking(TrackingStatus.TRACKING)
        assertTrue(scene.beginAiming() && scene.place(spot))
        scene.useSurvey(scan)
        assertTrue(scene.lock())
        val data = assertNotNull(scene.streetLight)
        assertEquals(2f, data[1])
        val dx = spot.origin.xMeters - spot.center.xMeters
        val dz = spot.origin.zMeters - spot.center.zMeters
        val scale = spot.parameters.diameterMeters / (2 * hypot(dx, dz))
        val measured = town.measure(null)
        measured.walls.sortedByDescending { it.trace.score }.forEachIndexed { index, wall ->
            val at = 4 + 8 * index
            assertEquals(-SphereProfile.CENTER_ABOVE_GROUND, data[at + 4].toDouble(), 1e-6)
            // Project the shader's left corner back to the original Blueprint line.
            val corner = WorldPoint.create(
                spot.center.xMeters + scale * (dz * data[at] + dx * data[at + 1]),
                spot.center.yMeters + spot.parameters.diameterMeters * .5 * data[at + 4],
                spot.center.zMeters + scale * (dz * data[at + 1] - dx * data[at]),
            )!!
            val camera = display(.07, .3)
            val seen = assertNotNull(camera.project(corner))
            val expected = assertNotNull(camera.project(town.world(wall.left, 0.0, measured.eye)!!))
            assertEquals(expected.xPixels, seen.xPixels, .01)
            assertEquals(expected.yPixels, seen.yPixels, .01)
        }
    }

    @Test
    fun pointsToALawnOutsideTheView() {
        val (scan, _) = offered()
        var t = 9.1
        // Positive yaw turns the phone to the left.
        for ((yaw, way) in listOf(.9 to "right", 1.7 to "right", -.9 to "left", -1.7 to "left")) {
            val brief = scan.advance(display(yaw), t, false)
            assertEquals("Tap the ground", brief.status, "A glance away does not flicker")
            assertFalse(brief.offersSpot)
            // Also while it looks for another lawn once a second.
            for (i in 6..40) {
                val frame = scan.advance(display(yaw), t + i * .1, false)
                assertEquals("Turn $way to see the open lawn", frame.status)
                assertFalse(frame.offersSpot)
            }
            assertEquals("Tap the ground", scan.advance(display(), t + 4.1, false).status)
            t += 5
        }
    }

    @Test
    fun withoutALawnTheGroundIsLeftToTheUser() {
        val scan = BlueprintScan()
        scan.advance(display(), 0.0, false)
        scan.accept(Street(36.0, listOf(Street.TOWER, Street.SCHOOL), lawns = emptyList()).survey())
        assertEquals(BlueprintPhase.SCANNING, scan.run(6.5, .1).phase, "Keeps looking for a while")
        assertTrue(scan.wantsImages)
        val frame = scan.run(9.0, 6.6)
        assertEquals(BlueprintPhase.CHOOSING, frame.phase)
        assertEquals("No open lawn found. Tap the ground yourself.", frame.status)
        assertEquals("2 buildings measured", frame.readout)
        assertFalse(frame.offersSpot)
        assertNull(scan.takeOffer(9.1))
        assertNotNull(scan.tap(frame, 600.0, 1900.0, 9.2))
    }

    @Test
    fun outlinesStayOnTheBuildingWhileThePhoneTurns() {
        val (scan, frame) = offered()
        fun height(camera: PlacementCamera, f: BlueprintFrame): Boolean {
            // The tower's left edge, from the ground to its roof.
            val m = town.measure(null)
            val w = m.walls.maxBy { it.height }
            val foot = camera.project(town.world(w.left, 0.0, m.eye)!!)!!
            val top = camera.project(town.world(w.left, w.left.range * (w.trace.left.top - w.trace.left.foot), m.eye)!!)!!
            return (0 until f.lines.size step 12).any { i ->
                abs(f.lines[i] - foot.xPixels) < 1 && abs(f.lines[i + 1] - foot.yPixels) < 1 &&
                    abs(f.lines[i + 2] - top.xPixels) < 1 && abs(f.lines[i + 3] - top.yPixels) < 1
            }
        }
        assertTrue(height(display(), frame))
        val turned = display(.08, .05)
        assertTrue(height(turned, scan.advance(turned, 9.2, false)))
        assertFalse(height(display(), scan.advance(turned, 9.3, false)))
    }

    @Test
    fun aTapChoosesTheGroundButNeverTheSkyOrAnOldFrame() {
        val (scan, frame) = offered()
        assertNull(scan.tap(frame, 600.0, 200.0, 9.1), "Above the horizon")
        val (_, foreign) = offered()
        assertNull(scan.tap(foreign, 600.0, 1900.0, 9.1), "Another scan's frame")
        val spot = assertNotNull(scan.tap(frame, 300.0, 2100.0, 9.1))
        val foot = WorldPoint.create(spot.center.xMeters, spot.center.yMeters - spot.parameters.elevationOffsetMeters, spot.center.zMeters)!!
        val pixel = display().project(foot)!!
        assertEquals(300.0, pixel.xPixels, .5)
        assertEquals(2100.0, pixel.yPixels, .5)
        assertEquals(-scan.eyeHeightMeters, foot.yMeters, .01)
        assertNull(scan.tap(frame, 300.0, 2100.0, 9.2))
    }

    @Test
    fun aTapNextToABuildingStandsClearOfItsWall() {
        val (scan, frame) = offered()
        val m = town.measure(null)
        val school = m.walls.minBy { it.height }
        val middle = school.left.mix(school.right, .5)
        // Four meters in front of the wall, toward the viewer.
        val beside = PlanPoint(middle.x - 4 * middle.x / middle.range, middle.z - 4 * middle.z / middle.range)
        val pixel = display().project(town.world(beside, 0.0, m.eye)!!)!!
        val spot = assertNotNull(scan.tap(frame, pixel.xPixels, pixel.yPixels, 9.1))
        val p = spot.parameters
        val plan = PlanPoint(spot.center.xMeters - town.origin.xMeters, spot.center.zMeters - town.origin.zMeters)
        val base = PlacementParameters.DEFAULT
        assertTrue(p.diameterMeters < .7 * p.distanceMeters * base.diameterMeters / base.distanceMeters)
        assertTrue(p.diameterMeters >= PlacementParameters.MIN_DIAMETER_METERS)
        assertTrue(town.clearance(plan, m) >= BuildingGap.needed(p.diameterMeters) - 1e-6)
        assertTrue(plan.to(beside) < 5, "No farther than it has to be")
        assertEquals(-scan.eyeHeightMeters, spot.center.yMeters - p.elevationOffsetMeters, 1e-6)
    }

    @Test
    fun aTapOnABuildingIsNoGround() {
        val (scan, frame) = offered()
        val m = town.measure(null)
        val tower = m.walls.maxBy { it.height }
        val window = display().project(town.world(tower.left.mix(tower.right, .5), 20.0, m.eye)!!)!!
        assertNull(scan.tap(frame, window.xPixels, window.yPixels, 9.1))
        assertEquals(BlueprintPhase.CHOOSING, scan.advance(display(), 9.2, false).phase, "Another tap is possible")
    }

    @Test
    fun theGapIsAQuarterOfTheWidthAndAtLeastFiveMeters() {
        assertEquals(7.5, BuildingGap.needed(5.0))
        assertEquals(15.0, BuildingGap.needed(20.0))
        assertEquals(60.0, BuildingGap.needed(80.0))
        for (clearance in listOf(7.5, 11.0, 15.0, 40.0)) {
            assertEquals(clearance, BuildingGap.needed(BuildingGap.widest(clearance)), 1e-9)
        }
    }

    @Test
    fun theSizeInTheScanIsTheSizePlacedForEveryModelAndFloor() {
        for (model in SceneModel.entries) for (floor in listOf(null, 4, 25)) {
            val (scan, _) = offered()
            scan.model = model
            if (floor != null) scan.correctFloor(floor)
            val frame = scan.run(10.6, 9.1)
            if (!frame.offersSpot) continue
            val p = assertNotNull(scan.takeOffer(10.7)).let { spot ->
                val m = town.measure(floor)
                val plan = PlanPoint(spot.center.xMeters - town.origin.xMeters, spot.center.zMeters - town.origin.zMeters)
                val width = spot.parameters.diameterMeters * if (model == SceneModel.UNIT01) .76 else 1.0
                assertTrue(town.clearance(plan, m) >= BuildingGap.needed(width) - 1e-6, "$model on floor $floor")
                spot.parameters
            }
            if (model == SceneModel.SPHERE) assertTrue(frame.readout.startsWith("${p.diameterMeters.roundToInt()} m sphere"), frame.readout)
        }
    }

    @Test
    fun aChosenModelStandsAtItsStartingSizeWhereTheDistanceAndTheBuildingsAllow() {
        for (model in SceneModel.entries) {
            val (scan, frame) = offered()
            scan.model = model
            val spot = assertNotNull(scan.tap(frame, 600.0, 1900.0, 9.1))
            val p = spot.parameters
            val start = model.startScale * minOf(model.realSizeMeters, 1.2 * p.distanceMeters)
            val m = town.measure(null)
            val room = town.clearance(PlanPoint(spot.center.xMeters - town.origin.xMeters, spot.center.zMeters - town.origin.zMeters), m)
            val share = if (model == SceneModel.UNIT01) .76 else 1.0
            if (room >= BuildingGap.needed(start * share)) assertEquals(start, p.diameterMeters, 1e-9)
            else assertEquals(room, BuildingGap.needed(p.diameterMeters * share), 1e-6)
            assertEquals(-scan.eyeHeightMeters, spot.center.yMeters - p.elevationOffsetMeters, 1e-6)
            assertTrue(spot.isOutsideShell())
        }
    }

    @Test
    fun aWeakScanSaysSoAndClaimsNothing() {
        val scan = BlueprintScan()
        val frame = scan.run(9.5)
        assertEquals(BlueprintPhase.WEAK, frame.phase)
        assertEquals("The phone hardly moved, so nothing was measured. Tap the ground yourself, or rescan and keep sliding sideways.", frame.status)
        assertEquals("", frame.readout)
        assertTrue(frame.basis.startsWith("Rough scale"))
        assertFalse(frame.offersSpot)
        assertEquals(0, frame.lines.size)
        assertNull(scan.takeOffer(9.6))
        assertNull(scan.tap(frame, 600.0, 100.0, 9.6))
        val spot = assertNotNull(scan.tap(frame, 600.0, 1900.0, 9.6))
        assertEquals(-SpherePlacement.EYE_HEIGHT_METERS, spot.center.yMeters - spot.parameters.elevationOffsetMeters, 1e-6)
        assertTrue("≈" in scan.advance(display(), 9.7, false).status, "An assumed scale is marked")
    }

    @Test
    fun aCorrectedFloorRescalesEverythingOnScreen() {
        val (scan, before) = offered()
        assertTrue(scan.likelyFloor in 9..15, "Floor ${scan.likelyFloor}")
        scan.correctFloor(20)
        val after = scan.advance(display(), 9.1, false).let { scan.run(10.6, 9.2) }
        assertEquals(20 * 2.7 + 1.5, scan.eyeHeightMeters, 1e-9)
        assertEquals("Scaled for floor 20", after.basis)
        assertNotEquals(before.readout, after.readout)
        assertTrue(after.offersSpot)
        val spot = assertNotNull(scan.takeOffer(10.7))
        assertEquals(-scan.eyeHeightMeters, spot.center.yMeters - spot.parameters.elevationOffsetMeters, 1e-6)
    }

    @Test
    fun reducedMotionFadesInsteadOfMoving() {
        val scan = BlueprintScan()
        scan.advance(display(), 0.0, true)
        scan.accept(town)
        scan.advance(display(), .1, true)
        // Both walls are at full height as soon as they show.
        val a = scan.advance(display(), 1.2, true)
        val b = scan.advance(display(), 2.4, true)
        val positions = { f: BlueprintFrame -> f.panels.toList().chunked(12).map { it.take(8) } }
        assertEquals(positions(b), positions(a))
        scan.run(6.0, 2.5, still = true)
        assertNotNull(scan.takeOffer(6.1))
        val fading = scan.advance(display(), 6.6, true)
        assertEquals(1f, fading.uniforms[7])
        assertTrue(fading.uniforms[3] in .1f..0.99f)
        assertEquals(BlueprintPhase.FINISHED, scan.advance(display(), 7.4, true).phase)
    }

    /** One view every half second, a centimeter apart, seen by a guide that follows a whole slide. */
    private fun slide(yaw: (Int) -> Double = { 0.0 }, wallAt: Int = Int.MAX_VALUE, pendingAt: Int = Int.MAX_VALUE): List<SlideGuidance> {
        val guide = SlideGuide()
        return (0..250).mapNotNull { i ->
            val views = 1 + i / 5
            guide.advance(display(yaw(views), views * .01), i * .1, views, views >= wallAt, views in pendingAt until wallAt, false)
        }
    }

    @Test
    fun theArrowNeverCountsTheSameCentimetersTwice() {
        for (steps in listOf(slide(), slide(wallAt = 20, pendingAt = 16), slide(wallAt = 6), slide(yaw = { if (it in 6..9) .3 else 0.0 }))) {
            val counted = steps.filter { it.state == SlideState.SLIDE }.map { it.centimeters }
            assertEquals(SlideGuidance.START.centimeters, counted.first())
            assertEquals(counted.sortedDescending(), counted)
            assertTrue(steps.zipWithNext().all { (a, b) -> b.progress >= a.progress })
            assertTrue(steps.all { it.progress < 1 && it.state != SlideState.DONE }, "Only the scan finishes the arrow")
            val end = steps.indexOfLast { it.state == SlideState.SLIDE }
            assertTrue(steps.drop(end + 1).all { it.state == SlideState.SLOW_DOWN })
        }
    }

    @Test
    fun aTurnThatAddsUpOverTheSlideIsNoticedAndForgiven() {
        // One and a half degrees with every centimeter, and back again.
        val steps = slide(yaw = { view -> -.026 * if (view <= 16) view else max(0, 32 - view) })
        val states = steps.map { it.state }
        val order = states.filterIndexed { i, s -> i == 0 || states[i - 1] != s }
        assertEquals(listOf(SlideState.SLIDE, SlideState.DO_NOT_TURN, SlideState.KEEP_IN_VIEW, SlideState.DO_NOT_TURN, SlideState.SLOW_DOWN), order)
        // Once a building is found there, the phone should stay there.
        val found = slide(yaw = { view -> -.026 * min(view, 16) }, pendingAt = 16)
        assertEquals(SlideState.SLOW_DOWN, found.last().state)
    }

    @Test
    fun theCheckmarkWaitsForAMeasuredBuilding() {
        val scan = BlueprintScan()
        scan.advance(display(), 0.0, false)
        scan.accept(town)
        var t = .1
        while (t < 9) {
            val frame = scan.advance(display(), t, false)
            val slide = frame.slide
            if (frame.phase == BlueprintPhase.SCANNING) assertTrue(slide != null && slide.state != SlideState.DONE)
            if (slide?.state == SlideState.DONE) assertTrue("2 buildings" in frame.readout || "lawn" in frame.readout)
            if (frame.phase == BlueprintPhase.CHOOSING) assertNull(slide)
            t += .1
        }
    }

    @Test
    fun everyLabelCharacterHasStrokes() {
        for (c in "0123456789.m≈") assertTrue(StrokeText.lines(c).isNotEmpty(), "Missing $c")
        assertTrue(StrokeText.width("12.3 m") > StrokeText.width("2.3 m"))
    }
}
