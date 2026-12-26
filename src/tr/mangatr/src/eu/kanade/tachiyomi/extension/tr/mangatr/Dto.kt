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
    val s: String,
)

@Serializable
class UiSyncVerifyDto(
    val k: String = "",
    val st: Long = 0L,
)

@Serializable
class UiSyncOpenRequestDto(
    val r: String,
    val t: Int = 0,
)

@Serializable
class UiSyncOpenDto(
    val c: String = "",
    val s: String = "",
    val d: String = "",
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
    val k: Long = 0L,
    val m: Int = 0,
    val c: List<Int> = emptyList(),
    val x: String?,
    val n: String?,
)
