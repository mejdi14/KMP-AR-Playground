package com.mejdi14.kmp_ar_playground

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Portable saved calibration. Use NightSphereExperience.restorePreset to enter a tracked world. */
class SkylinePreset internal constructor(
    internal val calibration: SkylineCalibration,
    val style: NightSphereStyle,
    val settings: NightSphereSettings,
)

object SkylinePresetCodec {
    const val VERSION = 1
    const val MAX_BYTES = 16_384

    fun encode(preset: SkylinePreset): String {
        val scene = preset.calibration
        val tap = scene.placement
        return Json.encodeToString(
            PresetRecord(
                VERSION, StoredStyle.from(preset.style),
                SettingsRecord(preset.settings.bloomStrength, preset.settings.spillStrength, preset.settings.reducedMotion),
                PlacementRecord(
                    PointRecord.from(tap.origin), PointRecord.from(tap.center), tap.parameters.distanceMeters,
                    tap.parameters.diameterMeters, tap.parameters.elevationOffsetMeters,
                ),
                RoofRecord(scene.roofline.depthMeters, List(scene.roofline.count) { i ->
                    val vertex = checkNotNull(scene.roofline.vertex(i))
                    CornerRecord(PointRecord.from(vertex.origin), PointRecord.from(vertex.position))
                }),
                scene.facade?.let(SpillRecord::from), scene.pavement?.let(SpillRecord::from),
            ),
        )
    }

    /** Reject malformed or unsupported versions before making any scene available to the host. */
    fun decode(text: String): SkylinePreset? {
        if (text.length > MAX_BYTES || text.encodeToByteArray().size > MAX_BYTES) return null
        val record = try {
            Json.decodeFromString<PresetRecord>(text)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (record.version != VERSION) return null

        val style = record.style.value
        val settings = NightSphereSettings.create(
            record.settings.bloomStrength, record.settings.spillStrength, record.settings.reducedMotion,
        ) ?: return null
        val placement = record.placement.toPlacement() ?: return null
        val roofline = record.roof.toRoofline() ?: return null
        val facade = record.facade?.let { it.toRegion() ?: return null }
        val pavement = record.pavement?.let { it.toRegion() ?: return null }
        val scene = SkylineCalibration(placement, roofline, facade, pavement)
        return if (scene.canRealign()) SkylinePreset(scene, style, settings) else null
    }
}

@Serializable
private data class PresetRecord(
    val version: Int,
    val style: StoredStyle,
    val settings: SettingsRecord,
    val placement: PlacementRecord,
    val roof: RoofRecord,
    val facade: SpillRecord?,
    val pavement: SpillRecord?,
)

@Serializable
private enum class StoredStyle(val value: NightSphereStyle) {
    @SerialName("blue-character") BLUE(NightSphereStyle.BLUE_CHARACTER),
    @SerialName("light-show") SHOW(NightSphereStyle.LIGHT_SHOW);

    companion object {
        fun from(style: NightSphereStyle): StoredStyle = when (style) {
            NightSphereStyle.BLUE_CHARACTER -> BLUE
            NightSphereStyle.LIGHT_SHOW -> SHOW
        }
    }
}

@Serializable
private data class SettingsRecord(val bloomStrength: Double, val spillStrength: Double, val reducedMotion: Boolean)

@Serializable
private data class PointRecord(val x: Double, val y: Double, val z: Double) {
    fun toPoint(): WorldPoint? = WorldPoint.create(x, y, z)

    companion object {
        fun from(point: WorldPoint) = PointRecord(point.xMeters, point.yMeters, point.zMeters)
    }
}

@Serializable
private data class PlacementRecord(
    val origin: PointRecord,
    val center: PointRecord,
    val distanceMeters: Double,
    val diameterMeters: Double,
    val elevationOffsetMeters: Double,
) {
    fun toPlacement(): SpherePlacement? {
        val parameters = PlacementParameters.create(distanceMeters, diameterMeters, elevationOffsetMeters) ?: return null
        return SpherePlacement(origin.toPoint() ?: return null, center.toPoint() ?: return null, parameters)
    }
}

@Serializable
private data class CornerRecord(val origin: PointRecord, val position: PointRecord) {
    fun toVertex(): RoofVertex? {
        return RoofVertex.create(origin.toPoint() ?: return null, position.toPoint() ?: return null)
    }
}

@Serializable
private data class RoofRecord(val depthMeters: Double, val corners: List<CornerRecord>) {
    fun toRoofline(): Roofline? {
        if (corners.size > Roofline.MAX_POINTS) return null
        return Roofline.create(depthMeters, corners.map { it.toVertex() ?: return null })
    }
}

@Serializable
private data class SpillRecord(
    val origin: PointRecord,
    val center: PointRecord,
    val widthDegrees: Double,
    val heightDegrees: Double,
) {
    fun toRegion(): SpillRegion? {
        return SpillRegion.create(origin.toPoint() ?: return null, center.toPoint() ?: return null, widthDegrees, heightDegrees)
    }

    companion object {
        fun from(region: SpillRegion) = SpillRecord(
            PointRecord.from(region.origin), PointRecord.from(region.center), region.widthDegrees, region.heightDegrees,
        )
    }
}
