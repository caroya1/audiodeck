package com.yxn.audiodeck.core

object OutputDevices {
    const val TYPE_BUILTIN_EARPIECE = 1
    const val TYPE_BUILTIN_SPEAKER = 2
    const val TYPE_WIRED_HEADSET = 3
    const val TYPE_WIRED_HEADPHONES = 4
    const val TYPE_LINE_ANALOG = 5
    const val TYPE_LINE_DIGITAL = 6
    const val TYPE_BLUETOOTH_A2DP = 8
    const val TYPE_HDMI = 9
    const val TYPE_HDMI_ARC = 10
    const val TYPE_USB_DEVICE = 11
    const val TYPE_USB_ACCESSORY = 12
    const val TYPE_DOCK = 13
    const val TYPE_AUX_LINE = 19
    const val TYPE_USB_HEADSET = 22
    const val TYPE_BLE_HEADSET = 26
    const val TYPE_BLE_SPEAKER = 27
    const val TYPE_HDMI_EARC = 29
    const val TYPE_DOCK_ANALOG = 31

    fun categoryFor(type: Int): OutputCategory? = when (type) {
        TYPE_BUILTIN_SPEAKER -> OutputCategory.SPEAKER
        TYPE_BUILTIN_EARPIECE -> OutputCategory.EARPIECE
        TYPE_BLUETOOTH_A2DP -> OutputCategory.BLUETOOTH
        TYPE_BLE_HEADSET, TYPE_BLE_SPEAKER -> OutputCategory.BLE
        TYPE_WIRED_HEADSET, TYPE_WIRED_HEADPHONES -> OutputCategory.WIRED
        TYPE_USB_HEADSET, TYPE_USB_DEVICE, TYPE_USB_ACCESSORY -> OutputCategory.USB
        TYPE_LINE_ANALOG, TYPE_LINE_DIGITAL, TYPE_AUX_LINE,
        TYPE_HDMI, TYPE_HDMI_ARC, TYPE_HDMI_EARC, TYPE_DOCK,
        TYPE_DOCK_ANALOG -> OutputCategory.OTHER
        else -> null
    }

    fun isMediaCandidate(type: Int): Boolean = categoryFor(type) != null

    fun deviceKey(type: Int, address: String, name: String): String = "$type|$address|$name"

    /**
     * Bluetooth/USB addresses are stable; built-ins have an empty address, so their
     * product name participates in matching to avoid confusing speaker and earpiece.
     */
    fun sameDevice(target: RouteTarget, type: Int, address: String, name: String): Boolean {
        if (target.type != type) return false
        if (target.address.isNotEmpty() || address.isNotEmpty()) return target.address == address
        return target.name == name
    }

    fun labelFor(type: Int, productName: String): String {
        val category = categoryFor(type) ?: return productName
        return when (category) {
            OutputCategory.SPEAKER -> "本机扬声器"
            OutputCategory.EARPIECE -> "听筒"
            OutputCategory.WIRED -> productName.ifBlank { "有线音频" }
            OutputCategory.USB -> productName.ifBlank { "USB 音频设备" }
            OutputCategory.BLUETOOTH -> productName.ifBlank { "蓝牙音频" }
            OutputCategory.BLE -> productName.ifBlank { "蓝牙 LE 音频" }
            OutputCategory.OTHER -> productName.ifBlank { category.displayName }
        }
    }
}
