package com.yxn.audiodeck.core

enum class ShizukuStatus {
    NOT_RUNNING,
    NEEDS_PERMISSION,
    DENIED,
    READY,
    API_ERROR
}

/** In-memory identity used for a route request; never persisted. */
data class RouteTarget(
    val type: Int,
    val address: String,
    val name: String
)

enum class OutputCategory(val displayName: String, val order: Int) {
    SPEAKER("本机扬声器", 0),
    EARPIECE("听筒", 1),
    BLUETOOTH("蓝牙音频", 2),
    BLE("蓝牙 LE 音频", 3),
    WIRED("有线音频", 4),
    USB("USB 音频", 5),
    OTHER("外接音频", 6)
}

data class OutputDevice(
    val id: Int,
    val type: Int,
    val address: String,
    val productName: String,
    val key: String,
    val label: String,
    val category: OutputCategory,
    val isEffective: Boolean
)

data class ActivePlayer(
    val piid: Int,
    val uid: Int,
    val pid: Int,
    val state: Int,
    val usage: Int,
    val sessionId: Int
) {
    val isPlaying: Boolean get() = state == 2
}

data class AudioUiState(
    val status: ShizukuStatus = ShizukuStatus.NOT_RUNNING,
    val statusDetail: String = "等待 Shizuku 服务",
    val engineUid: Int? = null,
    val routeSupported: Boolean = false,
    val bluetoothRouteSupported: Boolean = false,
    val volumeSupported: Boolean = false,
    val mediaStrategyId: Int? = null,
    val outputs: List<OutputDevice> = emptyList(),
    val effectiveLabels: List<String> = emptyList(),
    val players: List<ActivePlayer> = emptyList(),
    val systemVolume: Int = 0,
    val systemVolumeMax: Int = 0,
    val audioMode: Int = 0,
    val lastError: String? = null
) {
    val ready: Boolean get() = status == ShizukuStatus.READY
    val activeUidCount: Int get() = players.map { it.uid }.distinct().size
    val playingUidCount: Int get() = players.filter { it.isPlaying }.map { it.uid }.distinct().size
}
