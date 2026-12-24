package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.plugins.walkingaid.ExploreObjectGroup
import com.fersaiyan.cyanbridge.plugins.walkingaid.WarningDecision
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.GlassesVideoRefusal
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidNotice
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidWords
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString

/** Walking Aid's sentences in the app language (Android WalkingAidSceneFormatter and its "said" texts). */
internal object IosWalkingAidWords : WalkingAidWords {
    override suspend fun notice(notice: WalkingAidNotice): String {
        val text = getString(resource(notice))
        val refusal = when (notice) {
            WalkingAidNotice.PHOTOS_LOW_BATTERY -> GlassesVideoRefusal.LOW_BATTERY
            WalkingAidNotice.PHOTOS_CAMERA_STUCK -> GlassesVideoRefusal.CAMERA_STUCK
            else -> return text
        }
        return "${refusal.text(platformLanguageTag())} $text"
    }

    private fun resource(notice: WalkingAidNotice): StringResource =
        when (notice) {
            WalkingAidNotice.SAFETY -> Res.string.walking_aid_safety_notice
            WalkingAidNotice.STARTING -> Res.string.walk_starting
            WalkingAidNotice.SEEING -> Res.string.walk_started
            WalkingAidNotice.CAMERA_LOST -> Res.string.walk_said_camera_lost
            WalkingAidNotice.CAMERA_BACK -> Res.string.walk_said_camera_back
            WalkingAidNotice.PHOTOS_INSTEAD, WalkingAidNotice.PHOTOS_LOW_BATTERY, WalkingAidNotice.PHOTOS_CAMERA_STUCK -> Res.string.walk_said_photos_instead
            WalkingAidNotice.PAUSED -> Res.string.walk_paused_locked
        }

    override suspend fun warning(decision: WarningDecision, clockHour: Int?): String = when (decision.kind) {
        "approaching" -> getString(
            Res.string.walking_aid_warning_approaching,
            getPluralString(noun(decision.label.orEmpty()), 1),
            position(decision.position, clockHour),
        )
        "obstacle" -> scene(ExploreObjectGroup(decision.label.orEmpty(), decision.position ?: "center", 1), clockHour)
            .replaceFirstChar { it.uppercase() }
        "ground" -> getString(Res.string.walk_warning_ground)
        else -> decision.message
    }

    override suspend fun scene(group: ExploreObjectGroup, clockHour: Int?): String {
        val noun = getPluralString(noun(group.label), group.count)
        val position = if (group.position == "around") getString(Res.string.walk_position_around) else position(group.position, clockHour)
        return if (group.count == 1) {
            getString(Res.string.walking_aid_explore_single, noun, position)
        } else {
            getString(Res.string.walk_explore_multiple, group.count, noun, position)
        }
    }

    suspend fun position(position: String?, clockHour: Int? = null): String =
        if (clockHour != null) {
            getPluralString(Res.plurals.walk_position_clock, clockHour, clockHour)
        } else {
            getString(
                when (position) {
                    "left" -> Res.string.walking_aid_position_left
                    "right" -> Res.string.walking_aid_position_right
                    else -> Res.string.walking_aid_position_center
                },
            )
        }

    /** The labels of WalkingAidYolox.LABELS. */
    private fun noun(label: String): PluralStringResource = when (label) {
        "person" -> Res.plurals.walk_object_person
        "bicycle" -> Res.plurals.walk_object_bicycle
        "car" -> Res.plurals.walk_object_car
        "motorcycle" -> Res.plurals.walk_object_motorcycle
        "bus" -> Res.plurals.walk_object_bus
        "truck" -> Res.plurals.walk_object_truck
        "dog" -> Res.plurals.walk_object_dog
        "traffic light" -> Res.plurals.walk_object_traffic_light
        "stop sign" -> Res.plurals.walk_object_stop_sign
        "traffic sign" -> Res.plurals.walk_object_traffic_sign
        "fire hydrant" -> Res.plurals.walk_object_fire_hydrant
        "bench" -> Res.plurals.walk_object_bench
        "chair" -> Res.plurals.walk_object_chair
        "stairs" -> Res.plurals.walk_object_stairs
        "door" -> Res.plurals.walk_object_door
        "pole" -> Res.plurals.walk_object_pole
        "bollard" -> Res.plurals.walk_object_bollard
        "tree" -> Res.plurals.walk_object_tree
        "trash can" -> Res.plurals.walk_object_trash_can
        "traffic cone" -> Res.plurals.walk_object_traffic_cone
        "road barrier" -> Res.plurals.walk_object_road_barrier
        "guard rail" -> Res.plurals.walk_object_guard_rail
        "manhole" -> Res.plurals.walk_object_manhole
        "crosswalk" -> Res.plurals.walk_object_crosswalk
        "tactile paving" -> Res.plurals.walk_object_tactile_paving
        "potted plant" -> Res.plurals.walk_object_potted_plant
        "electrical box" -> Res.plurals.walk_object_electrical_box
        "bicycle rack" -> Res.plurals.walk_object_bicycle_rack
        "street light" -> Res.plurals.walk_object_street_light
        "bus stop" -> Res.plurals.walk_object_bus_stop
        "table" -> Res.plurals.walk_object_table
        "couch" -> Res.plurals.walk_object_couch
        "bed" -> Res.plurals.walk_object_bed
        "toilet" -> Res.plurals.walk_object_toilet
        "sink" -> Res.plurals.walk_object_sink
        "refrigerator" -> Res.plurals.walk_object_refrigerator
        "tv" -> Res.plurals.walk_object_tv
        "elevator" -> Res.plurals.walk_object_elevator
        "escalator" -> Res.plurals.walk_object_escalator
        "handrail" -> Res.plurals.walk_object_handrail
        else -> Res.plurals.walk_object_unknown
    }
}
