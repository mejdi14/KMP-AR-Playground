package com.mejdi14.kmp_ar_playground

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*
import kotlin.test.*

class ForegroundReplayTest {
    @Test fun rotatedCroppedPaddedPlanes() {
        for (d16 in listOf(true, false)) {
            val b = ByteBuffer.allocate(200).order(ByteOrder.nativeOrder())
            b.position(3)
            for (y in 0..3) for (x in 0..3) {
                val value = y*10+x
                if (d16) b.putShort(3+y*25+x*4,(40000+value).toShort())
                else b.put(3+y*25+x*4,value.toByte())
            }
            val out = IntArray(4)
            val uv = floatArrayOf(.25f,.25f,.75f,.25f,.75f,.75f,.25f,.75f)
            for (turn in 0..3) {
                val corners = FloatArray(8)
                for ((i,j) in listOf(0,1,3,2).withIndex()) {
                    uv.copyInto(corners, i*2, (j+turn)%4*2, (j+turn)%4*2+2)
                }
                assertTrue(samplePlane(b,25,4,4,4,corners,2,2,out,d16))
                val expected = listOf(11,12,22,21)
                assertEquals(listOf(0,1,3,2).map { expected[(it+turn)%4] + if (d16) 40000 else 0 },out.toList())
            }
            assertFalse(samplePlane(b,2,4,4,4,uv,2,2,out,d16))
            assertFalse(samplePlane(b.apply { limit(78) },25,4,4,4,uv,2,2,out,d16))
        }
    }

    @Test fun cameraClockAndReprojectedConfidence() {
        val frame = 2_000_000_000L
        val camera = frame+700_000
        val sensor = SensorClock()
        assertTrue(sensor.check(frame+1_000_000L, camera, 2_000_000L))
        assertFalse(sensor.check(frame+1_000_000L, frame-33_000_000L, 2_000_000L))
        val raw = camera-66_000_000L
        assertTrue(pairedConfidence(raw, raw, camera))
        assertTrue(pairedConfidence(raw, camera, camera))
        assertFalse(pairedConfidence(raw, camera-33_000_000L, camera))
        assertFalse(pairedConfidence(camera-500_000_000L, camera, camera))
        assertFalse(pairedConfidence(camera+1, camera, camera))
    }

    @Test fun markedFrameIsWorldLocked() {
        val strip = WindowBar(WorldPoint.create(.1,0.0,-1.0)!!,.02f,0f)
        val projection = floatArrayOf(1f,0f,0f,0f,0f,1f,0f,0f,0f,0f,-1f,-1f,0f,0f,-1f,0f)
        val edges = FloatArray(6)
        fun inside(x: Float) = edges[0]*x + edges[2] > 0 && edges[3]*x + edges[5] > 0
        strip.project(projection,edges)
        assertTrue(inside(.1f))
        assertFalse(inside(0f))
        projection[12] = -.1f
        strip.project(projection,edges)
        assertFalse(inside(.1f))
        assertTrue(inside(0f))
    }

    @Test fun timestampsAndTrackingBreak() {
        val c = SensorClock()
        assertTrue(c.check(110,100,20))
        c.stamp = 100
        assertTrue(c.check(120,100,20))
        assertEquals(1,c.repeats)
        for (time in listOf(0L,99,121)) assertFalse(c.check(120,time,20))
        assertFalse(c.check(121,100,20))
        assertEquals(4,c.rejected)
        val f = FrameClock()
        assertTrue(f.accept(5,1))
        assertEquals(0f,f.visibility(true))
        assertEquals(1f,f.visibility(true,220000001))
        assertFalse(f.accept(5,220000002))
        assertEquals("stalled",f.decision)
        assertEquals(0f,f.visibility(false))
        assertTrue(f.accept(6,250000000))
        assertEquals(0f,f.visibility(true))
        assertEquals(.5f,f.visibility(true,360000000))
    }

    @Test fun rawAgreementAndBoundedRigidHistory() {
        val g = ForegroundFusion(64,48)
        val view = FloatArray(16).apply { this[0]=1f; this[5]=1f; this[10]=1f; this[15]=1f }
        g.camera.set(view,view)
        val probe = 24*64+25
        fun bar(depth: Int, rawZ: Int, confidence: Int) {
            g.dense.fill(12000)
            g.luma.fill(75)
            for (row in 0 until 48) for (x in 24..26) {
                val i = row*64+x
                g.luma[i] = 132
                g.dense[i] = depth
                g.raw[i] = rawZ
                g.confidence[i] = confidence
            }
        }
        // Sparse confidence is evidence only for its raw range.
        bar(1000,9000,230)
        g.process(1_000_000_000L,true,true,true)
        assertEquals(0f,g.coverage[probe])
        bar(5100,5100,255)
        g.process(1_033_000_000L,true,true,true)
        assertEquals(1f,g.coverage[probe])
        assertEquals(5.1f,g.meters[probe],.001f)
        repeat(6) { i ->
            g.process(1_066_000_000L+i*33_000_000L,true,false,false)
            if (i == 0) assertEquals(1f,g.coverage[probe])
            if (i == 3) assertTrue(g.coverage[probe] in .4f.. .6f)
        }
        assertEquals(0f,g.coverage[probe])
        bar(5100,5100,25)
        g.process(1_270_000_000L,true,true,true)
        assertTrue(g.coverage[probe] in .5f.. .7f)
        g.dense.fill(0)
        g.raw.fill(0)
        g.luma.fill(75)
        g.process(1_303_000_000L,true,false,false)
        assertEquals(0f,g.coverage[probe])
        g.process(2_303_000_000L,true,false,false)
        assertEquals(0,g.motion)
    }

    @Test fun windowTimeline() {
        val dir = File(checkNotNull(System.getProperty("skyline.replayDir"))).apply { mkdirs() }
        val index = StringBuilder()
        val g = ForegroundFusion(160,90)
        val n = g.coverage.size
        val out = ByteBuffer.allocate(n*7).order(ByteOrder.LITTLE_ENDIAN)
        val truth = ByteArray(n)
        val clock = FrameClock()
        var t = 1_000_000_000L
        fun frame(name: String, shift: Int = 0, step: Int = 0, depth: Boolean = true,
                  repeatDepth: Boolean = false, tracking: Boolean = true) {
            t += 33_333_333
            assertTrue(clock.accept(t,t))
            val yaw = atan(shift/120.0)
            val cs = cos(yaw).toFloat()
            val sn = sin(yaw).toFloat()
            val tx = step/100f
            g.camera.set(floatArrayOf(cs,0f,sn,0f,0f,1f,0f,0f,-sn,0f,cs,0f,-cs*tx,0f,-sn*tx,1f),
                floatArrayOf(1.5f,0f,0f,0f,0f,240f/90,0f,0f,0f,0f,-1f,-1f,0f,0f,-1f,0f))
            for (i in 0 until n) {
                val x = i%160
                val y = i/160
                val u = (x+.5-80)/120
                val ray = (cs*u-sn)/(sn*u+cs)
                val sky = floor(ray*120+80).toInt()
                val wx = floor((ray+tx)*120+80).toInt()
                val bar = name.startsWith("bar") && wx in 72..74 && y in 21..78
                val finger = x - when (name) {
                    "handEnter" -> -19
                    "handMove" -> -9
                    else -> 0
                }
                val hand = (name.startsWith("hand") || name == "dim") && finger in 64..97 &&
                    (y in 21..46 || y in 47..65 && (finger-64)%9 < 5)
                val full = name == "full" && x in 45..115 && y in 15..77
                truth[i] = if (bar || hand || full) 1 else 0
                val city = 48 + (sky*3 + y*2).mod(58)
                g.luma[i] = when {
                    bar -> 151
                    name == "dim" && hand -> 106 + (x*7 + y*3)%13
                    hand || full -> 183 + (x+y)%11
                    name == "handEnter" || name == "handMove" -> city + ((x*37 + y*83)%9-4)
                    name == "exposure" -> (city*1.35+21).roundToInt()
                    name == "reflection" && x in 58..96 -> city+10
                    else -> city
                }
                g.dense[i] = when {
                    !depth -> 0
                    name.startsWith("pane") && x in 50..110 && y in 24..74 -> 800
                    name == "noise" && i%13 == 0 -> 450
                    name == "noise" && i%23 == 0 -> 65535
                    bar -> 1000
                    hand && name == "handSparse" && i%5 == 0 -> 400
                    else -> 12000
                }
                g.raw[i] = if (bar && depth && y%3 == 0) 1020 else 0
                g.confidence[i] = if (g.raw[i] > 0) 235 else 0
            }
            if (tracking) {
                clock.visibility(true)
                g.process(t,true,depth && !repeatDepth,depth && !repeatDepth)
            } else {
                clock.visibility(false)
                g.reset()
            }
            val mask = g.coverage.copyOf()
            assertTrue(clock.accept(t,t+100))
            assertFalse(clock.fresh)
            if (tracking) g.process(t,false,false,false)
            assertContentEquals(mask,g.coverage)
            g.pack(out,true)
            out.limit(out.capacity()).position(n*4)
            out.put(truth)
            for (d in g.dense) out.putShort(d.toShort())
            dir.resolve("occ-$t").writeBytes(out.array())
            index.appendLine("$t $name ${if (tracking) 1 else 0}")
            val fg = truth.indices.count { truth[it].toInt() != 0 }
            val missed = truth.indices.count { truth[it].toInt() != 0 && mask[it] < .5f }
            val falsePixels = truth.indices.count { truth[it].toInt() == 0 && mask[it] >= .5f }
            assertTrue(falsePixels < 20, "$name false $falsePixels")
            val tolerance = if (name == "dim") .45 else .08
            assertTrue(missed <= fg*tolerance, "$name missed $missed of $fg")
        }
        frame("clear")
        frame("noise")
        frame("pane")
        frame("paneRepeat",repeatDepth = true)
        frame("reflection")
        frame("exposure")
        frame("handEnter",depth = false)
        frame("handMove",depth = false)
        frame("handSparse")
        repeat(17) { frame("handHold",depth = false) }
        frame("exit",depth = false)
        frame("full",depth = false)
        frame("clearAgain")
        frame("pan",shift = 4)
        frame("loss",tracking = false)
        frame("barStart")
        frame("barPan",shift = 3)
        frame("barStep",shift = 5,step = 4,depth = false)
        frame("barReturn",shift = 3,step = 3)
        frame("barRepeat",shift = 3,step = 3,repeatDepth = true)
        frame("lostAgain",tracking = false)
        frame("resume",depth = false)
        frame("dim",depth = false)
        frame("dimExit",depth = false)
        dir.resolve("occlusion.timeline").writeText(index.toString())
    }
}
