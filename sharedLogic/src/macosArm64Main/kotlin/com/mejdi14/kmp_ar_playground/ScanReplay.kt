@file:OptIn(ExperimentalForeignApi::class)

package com.mejdi14.kmp_ar_playground

import com.mejdi14.kmp_ar_playground.SurveyMap.Companion.AGREE
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.serialization.json.*
import platform.posix.*
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.round
import kotlin.system.exitProcess
import kotlin.time.measureTime

/**
 * Runs a recorded scan through the same code as the phone and writes what it considered and refused.
 * The recording is described in docs/SCAN_RECORDING.md. tools/scan_review.py turns the output into a report.
 */
fun main(args: Array<String>) {
    if (args.isEmpty() || args[0].startsWith("-")) {
        println("Usage: scanReplay.kexe <recording directory> [output directory]")
        println("Writes replay.jsonl to <recording directory>.review unless told otherwise.")
        exitProcess(if (args.isEmpty()) 2 else 0)
    }
    val recording = args[0].trimEnd('/')
    val output = args.getOrNull(1)?.trimEnd('/') ?: "$recording.review"
    val events = readText("$recording/events.jsonl") ?: fail("Can't read $recording/events.jsonl")
    if (mkdir(output, 0x1EDu.convert()) != 0 && errno != EEXIST) fail("Can't create $output")
    val file = fopen("$output/replay.jsonl", "w") ?: fail("Can't write $output/replay.jsonl")
    val images = fopen("$recording/views.bin", "rb")
    val replay = ScanReplay(
        write = { line -> if (fputs(line + "\n", file) < 0) fail("Can't write $output/replay.jsonl") },
        read = { offset, count -> images?.let { readBytes(it, offset, count) } },
    )
    replay.run(events)
    images?.let { fclose(it) }
    if (fclose(file) != 0) fail("Can't finish $output/replay.jsonl")
    println("$output/replay.jsonl")
    println(replay.verdict)
}

private fun fail(message: String): Nothing {
    fputs(message + "\n", stderr)
    exitProcess(1)
}

private fun readBytes(file: CPointer<FILE>, offset: Long, count: Int): ByteArray? {
    if (offset < 0 || count <= 0 || fseeko(file, offset, SEEK_SET) != 0) return null
    val bytes = ByteArray(count)
    val got = bytes.usePinned { fread(it.addressOf(0), 1.convert(), count.convert(), file) }
    return bytes.takeIf { got.toLong() == count.toLong() }
}

private fun readText(path: String): String? {
    val file = fopen(path, "rb") ?: return null
    try {
        if (fseeko(file, 0, SEEK_END) != 0) return null
        val size = ftello(file)
        if (size == 0L) return ""
        return readBytes(file, 0, size.toInt())?.decodeToString()
    } finally {
        fclose(file)
    }
}

/** Everything refused since the last [reset]. Counts are complete. Only the closest misses keep their details. */
private class Notes : SurveyObserver {
    class Refusal(val stage: String, val left: Corner, val right: Corner, val fault: WallFault) {
        /** How far off it was, as a share of the limit. */
        val miss = fault.limit.let { if (it == 0.0) abs(fault.value) else abs(fault.value - it) / abs(it) }
    }

    val refusals = mutableListOf<Refusal>()
    val settled = mutableListOf<WallTrace>()
    val ground = IntArray(LawnCheck.entries.size)
    val lawns = mutableListOf<Pair<LawnSearch, OpenSpot?>>()
    var map: SurveyMap? = null
    var edges = emptyList<PlumbEdge>()
    var edgeCount = 0
    var corners = 0
    var found: List<WallTrace>? = null

    fun reset() {
        refusals.clear()
        settled.clear()
        lawns.clear()
        ground.fill(0)
        edges = emptyList()
        edgeCount = 0
        corners = 0
        found = null
    }

    override fun mapped(map: SurveyMap) { this.map = map }
    override fun searching(count: Int, edges: List<PlumbEdge>) { edgeCount = count; this.edges = edges }
    override fun houseCorners(count: Int) { corners = count }
    override fun refused(stage: String, left: Corner, right: Corner, check: WallCheck, value: Double, limit: Double) {
        refusals += Refusal(stage, left, right, WallFault(check, value, limit))
    }
    override fun found(walls: List<WallTrace>) { found = walls }
    override fun settled(wall: WallTrace) { settled += wall }
    override fun ground(block: Int, check: LawnCheck, value: Double, limit: Double) {
        // Only ground that could be in front of a building. The sky is never green either.
        if (SurveyMap.slope(block / SurveyMap.BLOCKS_ACROSS * SurveyMap.BLOCK.toDouble()) < -.05) ground[check.ordinal]++
    }
    override fun searched(search: LawnSearch, spot: OpenSpot?) { lawns += search to spot }
}

private class ScanReplay(private val write: (String) -> Unit, private val read: (Long, Int) -> ByteArray?) {
    private companion object {
        /** Closest refusals kept for each way of looking. */
        const val CLOSEST = 30
        /** These lost to a better outline, so they explain nothing. They are only counted. */
        val REPLACED = setOf(WallCheck.OVERLAPPED, WallCheck.TOO_MANY, WallCheck.JOINED, WallCheck.STACKED, WallCheck.BEHIND_LOWER)
        /** More than a phone shows between a tap and the frame it was aimed at. */
        const val RECENT = 30
    }

    private val seen = Notes()
    private val judged = Notes()
    private val surveyor = SiteSurveyor().also { it.observer = seen }
    private val scan = BlueprintScan().also { it.observer = judged }
    private val surveys = mutableMapOf<Int, SiteSurvey?>()
    private val recent = ArrayDeque<Pair<Double?, BlueprintFrame>>()
    private val differences = mutableMapOf<String, Int>()
    private val problems = mutableListOf<String>()
    private var first: String? = null
    private var version = 1
    private var ended = false
    private var frames = 0
    private var views = 0
    private var line = 0

    val verdict get() = first?.let { "First difference: $it" }
        ?: if (problems.isEmpty()) "The replay matches the recording." else "No difference found, but the replay is incomplete: ${problems.first()}"

    fun run(text: String) {
        emit("header") {
            put("version", 1)
            putJsonArray("checks") { WallCheck.entries.forEach { add(it.name) } }
            put("step", SurveyMap.STEP)
            put("block", SurveyMap.BLOCK)
            put("blocksAcross", SurveyMap.BLOCKS_ACROSS)
            put("top", SurveyMap.TOP)
            put("mostViews", SurveyMap.MAX_SAMPLES)
            put("placeMeters", SurveyMap.PLACE_METERS)
        }
        val lines = text.split('\n')
        lines.forEachIndexed { i, raw ->
            line = i + 1
            if (raw.isBlank()) return@forEachIndexed
            val event = try {
                Json.parseToJsonElement(raw) as? JsonObject
            } catch (_: Exception) {
                null
            }
            if (event == null) {
                problem(if (i == lines.lastIndex) "The last line was cut off." else "Line $line can't be read.")
            } else try {
                play(event)
            } catch (e: Exception) {
                problem("Line $line, ${event.text("event")}: ${e.message ?: e::class.simpleName}")
            }
        }
        if (!ended) problem("No end event. The recording was cut short.")
        emit("summary") {
            put("firstDifference", first)
            putJsonObject("differences") { differences.forEach { (k, v) -> put(k, v) } }
            putJsonArray("problems") { problems.forEach { add(it) } }
            put("views", views)
            put("frames", frames)
            put("ended", ended)
        }
    }

    private fun play(e: JsonObject) {
        when (e.text("event")) {
            "start" -> {
                version = e.int("version") ?: 1
                if (version != 1) problem("Recorded in version $version, read as version 1.")
                e.text("model")?.let { scan.model = model(it) }
            }
            "model" -> scan.model = model(e.text("slot") ?: return problem("Line $line has no model."))
            "view" -> view(e)
            "accept" -> accept(e)
            "frame" -> frame(e)
            "floor" -> {
                judged.reset()
                scan.correctFloor(e.int("value") ?: return problem("Line $line has no floor."))
                emit("floor") {
                    put("line", line)
                    put("value", e.int("value"))
                    putRefusals(judged.refusals)
                }
            }
            "tap" -> tap(e)
            "offer" -> {
                val placed = scan.takeOffer(e.double("seconds") ?: return problem("Line $line has no time.")) != null
                compare("offer", "placed", e["placed"]?.jsonPrimitive?.booleanOrNull, placed)
            }
            "end" -> {
                ended = true
                val omitted = e.int("viewsOmitted") ?: 0
                if (omitted > 0) problem("$omitted surveyed images were left out of the recording, so later views can't match.")
                e.text("error")?.takeIf { it.isNotEmpty() }?.let { problem("The recorder reported: $it") }
            }
        }
    }

    private fun model(name: String) = SceneModel.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
        ?: null.also { problem("Unknown model $name, replayed as a fitted sphere.") }

    private fun camera(e: JsonObject): PlacementCamera? {
        val c = (e["camera"] as? JsonArray)?.map { it.jsonPrimitive.double } ?: return null
        if (c.size != 15) return null
        val origin = WorldPoint.create(c[0], c[1], c[2]) ?: return null
        return PlacementCamera.create(origin, c[3], c[4], c[5], c[6], c[7], c[8], c[9], c[10], c[11], c[12], c[13], c[14])
    }

    private fun view(e: JsonObject) {
        val id = e.int("id") ?: return problem("Line $line is a view without a number.")
        if (id != views && problems.none { it.startsWith("View numbers") }) {
            problem("View numbers jump from ${views - 1} to $id. An image is missing, so later views can't match.")
        }
        views = id + 1
        val camera = camera(e) ?: return problem("View $id has no usable camera.")
        val width = e.int("width") ?: 0
        val height = e.int("height") ?: 0
        val lumaBytes = e.int("lumaBytes") ?: (width * height)
        val tintBytes = e.int("tintBytes") ?: 0
        val offset = e["offset"]?.jsonPrimitive?.longOrNull ?: return problem("View $id has no image offset.")
        val luma = read(offset, lumaBytes) ?: return problem("The image of view $id is missing from views.bin.")
        val tintWidth = e.int("tintWidth") ?: 0
        val tintHeight = e.int("tintHeight") ?: 0
        val tint = if (tintBytes == 0) null else read(offset + lumaBytes, tintBytes)
            ?.takeIf { tintWidth > 0 && tintHeight > 0 && it.size == 2 * tintWidth * tintHeight }
            ?.let { SurveyTint(it, tintWidth, tintHeight) }
            ?: null.also { problem("The color of view $id can't be read.") }

        val wanted = surveyor.needs(camera)
        seen.reset()
        var survey: SiteSurvey? = null
        val took = measureTime { survey = surveyor.survey(luma, width, height, camera, tint) }
        val result = survey
        surveys[id] = result
        compare("view $id", "added", e["added"]?.jsonPrimitive?.booleanOrNull, result != null)
        if (result != null) {
            compare("view $id", "samples", e.int("samples"), result.samples)
            compare("view $id", "dark", e["dark"]?.jsonPrimitive?.booleanOrNull, result.dark)
        }
        val map = seen.map
        val searched = seen.found != null
        // A search only happens at every other view. Listing the edges again changes nothing.
        // The map keeps the heading of the first view. Everything is listed as this view shows it, like the walls.
        val drift = map?.drift ?: 0.0
        val edges = if (searched || map == null || result == null) seen.edges else WallFinder(map).edges().also { seen.edgeCount = it.size }
        emit("view") {
            put("line", line)
            put("id", id)
            put("cameraTime", e.double("cameraTime"))
            put("added", result != null)
            if (result == null) put("ignored", if (!wanted) "position" else "image size")
            put("replayMilliseconds", took.inWholeMicroseconds / 1000.0)
            if (result == null || map == null) return@emit
            put("samples", result.samples)
            put("drift", drift.short(5))
            put("dark", result.dark)
            put("pending", result.pendingWall)
            put("searched", searched)
            var voted = 0
            var settled = 0
            for (i in map.across.indices) {
                val x = map.across[i].toInt()
                val y = map.down[i].toInt()
                if (x == 0 && y == 0) continue
                voted++
                if (x * x + y * y >= AGREE * AGREE) settled++
            }
            put("votedCells", voted)
            put("settledCells", settled)
            put("edgeCount", seen.edgeCount)
            putJsonArray("edges") {
                edges.take(WallFinder.MAX_EDGES).forEach {
                    addJsonArray {
                        add((map.azimuth(it.column.toDouble()) + drift).short(5))
                        add(SurveyMap.slope(it.top.toDouble()).short(5))
                        add(SurveyMap.slope(it.foot.toDouble()).short(5))
                        add(it.support)
                    }
                }
            }
            putJsonArray("walls") { result.walls.forEach { add(wall(it)) } }
            putJsonArray("settledNow") { seen.settled.forEach { add(wall(it.moved(drift, 0.0))) } }
            put("lawnLeft", (map.azimuth(0.0) + drift).short(5))
            putJsonArray("lawn") { for (b in 0 until SurveyMap.BLOCKS_ACROSS * SurveyMap.BLOCKS_DOWN) if (map.lawn(b)) add(b) }
            putJsonObject("groundRefused") {
                for (check in LawnCheck.entries) if (seen.ground[check.ordinal] > 0) put(check.name, seen.ground[check.ordinal])
            }
            if (searched) {
                put("houseCorners", seen.corners)
                putJsonArray("candidates") { seen.found.orEmpty().forEach { add(wall(it.moved(drift, 0.0))) } }
                putRefusals(seen.refusals, drift)
            }
        }
    }

    private fun accept(e: JsonObject) {
        val id = e.int("view") ?: return problem("Line $line accepts no view.")
        val survey = surveys[id] ?: return problem("The phone accepted view $id, but there is no replayed survey for it.")
        judged.reset()
        scan.accept(survey)
        val m = survey.measure(scan.floor)
        emit("accept") {
            put("line", line)
            put("view", id)
            put("eye", m.eye.short(3))
            put("scale", m.scale.name)
            put("settled", survey.walls.size)
            putJsonArray("measured") {
                m.walls.forEach {
                    addJsonObject {
                        put("index", it.index)
                        put("width", it.width.short(2))
                        put("height", it.height.short(2))
                        put("range", it.left.range.short(2))
                    }
                }
            }
            putRefusals(judged.refusals)
        }
    }

    private fun frame(e: JsonObject) {
        val seconds = e.double("seconds") ?: return problem("Line $line is a frame without a time.")
        val camera = camera(e) ?: return problem("Frame at line $line has no usable camera.")
        val still = e["reducedMotion"]?.jsonPrimitive?.booleanOrNull ?: false
        judged.reset()
        val f = scan.advance(camera, seconds, still)
        frames++
        recent.addLast(e.double("cameraTime") to f)
        if (recent.size > RECENT) recent.removeFirst()
        val at = "frame $frames"
        e.text("phase")?.let { compare(at, "phase", it.uppercase(), f.phase.name) }
        compare(at, "status", e.text("status"), f.status)
        compare(at, "readout", e.text("readout"), f.readout)
        compare(at, "offersSpot", e["offersSpot"]?.jsonPrimitive?.booleanOrNull, f.offersSpot)
        compare(at, "walls", e.int("walls"), f.panels.size / 12)
        // A redraw of the same picture needs no second copy of the drawing.
        val fresh = e["fresh"]?.jsonPrimitive?.booleanOrNull ?: true
        emit("frame") {
            put("line", line)
            put("index", frames)
            put("seconds", seconds)
            put("cameraTime", e.double("cameraTime"))
            put("phase", f.phase.name)
            put("status", f.status)
            put("readout", f.readout)
            put("offersSpot", f.offersSpot)
            put("walls", f.panels.size / 12)
            if (fresh && f.lines.isNotEmpty()) putJsonArray("lines") {
                // Ends and opacity. Letters would only repeat the readout.
                for (i in f.lines.indices step 12) if (f.lines[i + 5] == 0f) addJsonArray {
                    for (k in 0..3) add(f.lines[i + k].toDouble().short(1))
                    add(f.lines[i + 11].toDouble().short(2))
                }
            }
        }
        for ((search, spot) in judged.lawns) emit("lawn") {
            put("line", line)
            put("seconds", seconds)
            putJsonObject("refused") {
                for (check in LawnCheck.entries) if (search.refused[check.ordinal] > 0) put(check.name, search.refused[check.ordinal])
            }
            put("widest", search.widest.short(2))
            put("needed", search.needed.short(2))
            if (spot != null) putJsonObject("spot") {
                put("x", spot.center.x.short(2))
                put("z", spot.center.z.short(2))
                put("clear", spot.clear.short(2))
                put("diameter", spot.diameter)
            }
        }
    }

    private fun tap(e: JsonObject) {
        val x = e.double("x")
        val y = e.double("y")
        val seconds = e.double("seconds")
        if (x == null || y == null || seconds == null) return problem("Tap at line $line has no position or time.")
        // The tap was aimed at the frame on screen, usually one or two older than the latest.
        val shown = e.double("cameraTime")
        val frame = (recent.lastOrNull { shown != null && it.first == shown } ?: recent.lastOrNull())?.second
            ?: return problem("Tap at line $line came before any frame.")
        if (shown == null) problem("Tap at line $line doesn't say which frame was on screen. The latest was used.")
        val placed = scan.tap(frame, x, y, seconds) != null
        compare("tap at line $line", "placed", e["placed"]?.jsonPrimitive?.booleanOrNull, placed)
        emit("tap") {
            put("line", line)
            put("seconds", seconds)
            put("placed", placed)
        }
    }

    private fun wall(w: WallTrace) = buildJsonObject {
        put("left", corner(w.left))
        put("right", corner(w.right))
        put("score", w.score.short(1))
        put("storey", w.storey.short(5))
        put("roofline", w.roofline.short(3))
        put("footline", w.footline.short(3))
        put("house", w.house)
    }

    private fun corner(c: Corner) = buildJsonArray {
        add(c.azimuth.short(5))
        add(c.top.short(5))
        add(c.foot.short(5))
    }

    /** All counts, and for each way of looking the refusals that got furthest and then missed by least. */
    private fun JsonObjectBuilder.putRefusals(all: List<Notes.Refusal>, drift: Double = 0.0) {
        putJsonObject("refused") {
            all.groupingBy { it.stage }.eachCount().keys.forEach { stage ->
                putJsonObject(stage) {
                    all.filter { it.stage == stage }.groupingBy { it.fault.check }.eachCount()
                        .entries.sortedBy { it.key }.forEach { (check, n) -> put(check.name, n) }
                }
            }
        }
        putJsonArray("closest") {
            all.filter { it.fault.check !in REPLACED }.groupBy { it.stage }.values.forEach { stage ->
                stage.sortedWith(compareByDescending<Notes.Refusal> { it.fault.check }.thenBy { it.miss }).take(CLOSEST).forEach { r ->
                    addJsonObject {
                        put("stage", r.stage)
                        put("check", r.fault.check.name)
                        put("value", r.fault.value.short(5))
                        put("limit", r.fault.limit.short(5))
                        put("left", corner(r.left.copy(azimuth = r.left.azimuth + drift)))
                        put("right", corner(r.right.copy(azimuth = r.right.azimuth + drift)))
                    }
                }
            }
        }
    }

    /** Fields a recording leaves out are not compared. */
    private fun <T> compare(at: String, field: String, recorded: T?, replayed: T) {
        if (recorded == null || recorded == replayed) return
        differences[field] = (differences[field] ?: 0) + 1
        if (first == null) first = "$at (line $line): $field was $recorded on the phone and $replayed here"
        if (differences.getValue(field) <= 20) emit("difference") {
            put("line", line)
            put("at", at)
            put("field", field)
            put("recorded", recorded.toString())
            put("replayed", replayed.toString())
        }
    }

    private fun problem(text: String) {
        if (problems.size < 50) problems += text
    }

    private fun emit(kind: String, fill: JsonObjectBuilder.() -> Unit) = write(buildJsonObject { put("kind", kind); fill() }.toString())

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.doubleOrNull?.toInt()
    private fun JsonObject.double(key: String) = (this[key] as? JsonPrimitive)?.doubleOrNull

    /** Rounded for reading. Null keeps a value that is not finite out of the JSON. */
    private fun Double.short(digits: Int): Double? = if (!isFinite()) null else 10.0.pow(digits).let { round(this * it) / it }
}
