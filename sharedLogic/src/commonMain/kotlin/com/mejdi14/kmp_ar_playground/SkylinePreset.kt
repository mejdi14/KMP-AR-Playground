package com.mejdi14.kmp_ar_playground

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Portable saved calibration. Use NightSphereExperience.restorePreset to enter a tracked world. */
class SkylinePreset internal constructor(
    internal val calibration: SkylineCalibration,
    val style: NightSphereStyle,
    val settings: NightSphereSettings,
    val pavement: PavementFinish = PavementFinish.DRY,
    val glass: Boolean = false,
)

object SkylinePresetCodec {
    const val VERSION = 1
    const val MAX_BYTES = 16_384

    fun encode(preset: SkylinePreset): String {
        val scene = preset.calibration
        val tap = scene.placement
        return Json.encodeToString(
            PresetRecord(
                VERSION, preset.style,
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
                scene.walls, preset.pavement, preset.glass, scene.paneYaw.takeIf { scene.facade != null },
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

        val settings = NightSphereSettings.create(
            record.settings.bloomStrength, record.settings.spillStrength, record.settings.reducedMotion,
        ) ?: return null
        val placement = record.placement.toPlacement() ?: return null
        val roofline = record.roof.toRoofline() ?: return null
        val facade = record.facade?.let { it.toRegion() ?: return null }
        val pavement = record.pavement?.let { it.toRegion() ?: return null }
        if (record.walls.size > StreetLight.MAX_WALLS || record.walls.any { !it.valid() }) return null
        val yaw = record.paneYaw ?: StreetLight.paneYaw(facade, placement)
        if (kotlin.math.abs(yaw) > kotlin.math.PI / 2 || (facade == null && yaw != 0.0)) return null
        val scene = SkylineCalibration(placement, roofline, facade, pavement, record.walls, yaw)
        return if (scene.canRealign()) SkylinePreset(scene, record.style, settings, record.finish, record.glass) else null
    }
}

@Serializable
private data class PresetRecord(
    val version: Int,
    val style: NightSphereStyle,
    val settings: SettingsRecord,
    val placement: PlacementRecord,
    val roof: RoofRecord,
    val facade: SpillRecord?,
    val pavement: SpillRecord?,
    // Absent in older version 1 presets and omitted for an empty scan.
    val walls: List<StreetWall> = emptyList(),
    val finish: PavementFinish = PavementFinish.DRY,
    val glass: Boolean = false,
    val paneYaw: Double? = null,
)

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
