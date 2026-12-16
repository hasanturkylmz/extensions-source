package eu.kanade.tachiyomi.extension.tr.mangatr

import kotlinx.serialization.Serializable

@Serializable
class ChallengeRequestDto(val challenge: String)

@Serializable
class UiSyncInitDto(
    val c: String = "",
    val s: String = "",
    val b: Int = 10,
)

@Serializable
class UiSyncVerifyRequestDto(
    val a: String,
    val p: String,
    val g: String,
)

@Serializable
class UiSyncVerifyDto(
    val k: String = "",
    val st: Long = 0L,
)

@Serializable
class UiSyncPanelsRequestDto(
    val r: String,
    val o: Int,
    val p: Int = 1,
)

@Serializable
class UiSyncPanelsDto(
    val pages: List<UiSyncPanelDto> = emptyList(),
)

@Serializable
class UiSyncPanelDto(
    val i: Int,
    val u: String,
    val k: Long,
    val m: Int,
    val c: List<Int>,
)
