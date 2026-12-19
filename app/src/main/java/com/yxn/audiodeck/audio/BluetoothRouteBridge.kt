package com.yxn.audiodeck.audio

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Optional privileged bridge for Bluetooth A2DP multi-device switching.
 *
 * AudioManager only exposes the active A2DP sink. When a phone keeps a second
 * headset connected as the A2DP fallback, that headset is absent from
 * AudioManager.getDevices(). We talk to the hidden Bluetooth binder through
 * Shizuku (shell identity) to enumerate connected A2DP sinks and switch the
 * active audio device. All APIs are looked up by reflection and every failure
 * degrades to "Bluetooth bridge unavailable" without affecting local audio.
 */
internal class BluetoothRouteBridge {
    data class Headset(
        val address: String,
        val name: String,
        val active: Boolean
    )

    private var manager: Any? = null
    private var managerCallback: Any? = null
    private var adapter: Any? = null
    private var source: Any? = null
    private var a2dpProfile: Any? = null
    private var nextProfileAttemptAt = 0L
    private var initialized = false
    private var managerCallbackBinder: ManagerCallbackBinder? = null

    @Volatile
    var available: Boolean = false
        private set

    fun initialize() {
        if (initialized) return
        initialized = true
        try {
            val uid = try {
                Shizuku.getUid()
            } catch (_: Throwable) {
                2000
            }
            val sm = Class.forName("android.os.ServiceManager")
            val raw = sm.getMethod("getService", String::class.java)
                .invoke(null, "bluetooth_manager") as? IBinder ?: return
            val mgr = Class.forName("android.bluetooth.IBluetoothManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, ShizukuBinderWrapper(raw)) ?: return
            val cbIface = Class.forName("android.bluetooth.IBluetoothManagerCallback")
            val stableBinder = ManagerCallbackBinder()
            managerCallbackBinder = stableBinder
            val cb = Proxy.newProxyInstance(
                cbIface.classLoader,
                arrayOf(cbIface)
            ) { _, method, _ ->
                if (method.name == "asBinder") stableBinder else defaultValue(method.returnType)
            }
            val register = mgr.javaClass.methods.firstOrNull {
                it.name == "registerAdapter" && it.parameterCount == 1
            } ?: return
            val adapterBinder = register.invoke(mgr, cb) as? IBinder ?: return
            val adapterProxy = Class.forName("android.bluetooth.IBluetooth\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, ShizukuBinderWrapper(adapterBinder)) ?: return
            val builder = Class.forName("android.content.AttributionSource\$Builder")
                .getConstructor(Int::class.javaPrimitiveType)
                .newInstance(uid)
            builder.javaClass.getMethod("setPackageName", String::class.java)
                .invoke(builder, if (uid == 2000) "com.android.shell" else "android")
            val attribution = builder.javaClass.getMethod("build").invoke(builder) ?: return
            manager = mgr
            managerCallback = cb
            adapter = adapterProxy
            source = attribution
            available = true
            ensureA2dpProfile()
        } catch (t: Throwable) {
            available = false
            Log.w(TAG, "Bluetooth route bridge unavailable", t)
        }
    }

    fun connectedHeadsets(): List<Headset> {
        if (!available) return emptyList()
        val adapter = adapter ?: return emptyList()
        val source = source ?: return emptyList()
        return try {
            val activeAddresses = invokeList(
                adapter,
                "getActiveDevices",
                A2DP_PROFILE,
                source
            ).mapNotNull { addressOf(it) }.toSet()
            val bonded = bondedDevices(adapter, source)
            val result = LinkedHashMap<String, Headset>()

            // Primary: the A2DP profile itself reports every connected sink
            // (including connected-but-fallback headsets).
            for (device in profileConnectedDevices()) {
                val addr = addressOf(device) ?: continue
                result[addr] = Headset(
                    address = addr,
                    name = remoteName(adapter, source, device, addr),
                    active = addr in activeAddresses
                )
            }
            // Include the currently active device even if profile callback failed.
            for (device in bonded) {
                val addr = addressOf(device) ?: continue
                if (addr in activeAddresses) {
                    result[addr] = Headset(
                        address = addr,
                        name = remoteName(adapter, source, device, addr),
                        active = true
                    )
                }
            }
            // Fallback when the profile proxy is unavailable: classic-connected
            // audio devices from the bonded list (filter obvious non-audio).
            if (result.isEmpty()) {
                for (device in bonded) {
                    val addr = addressOf(device) ?: continue
                    if (!isClassicConnected(adapter, source, device)) continue
                    if (!looksLikeAudio(adapter, source, device, addr)) continue
                    result[addr] = Headset(
                        address = addr,
                        name = remoteName(adapter, source, device, addr),
                        active = addr in activeAddresses
                    )
                }
            }
            result.values.sortedWith(
                compareByDescending<Headset> { it.active }.thenBy { it.name.lowercase() }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Bluetooth headset enumeration failed", t)
            emptyList()
        }
    }

    fun setActiveA2dp(address: String): Boolean {
        if (!available) return false
        val adapter = adapter ?: return false
        val source = source ?: return false
        val device = (profileConnectedDevices() + bondedDevices(adapter, source))
            .firstOrNull { addressOf(it)?.equals(address, ignoreCase = true) == true }
            ?: return false
        val method = adapter.javaClass.methods.firstOrNull {
            it.name == "setActiveDevice" &&
                it.parameterCount == 3 &&
                it.parameterTypes[0].name == "android.bluetooth.BluetoothDevice"
        }
        // Prefer the A2DP profile's own setActiveDevice(device, source) when the
        // profile callback is available: it is the path used by the system
        // Bluetooth output picker and does not need MODIFY_PHONE_STATE.
        val profile = a2dpProfile
        if (profile != null) {
            try {
                val profileMethod = profile.javaClass.methods.firstOrNull {
                    it.name == "setActiveDevice" &&
                        it.parameterCount == 2 &&
                        it.parameterTypes[0].name == "android.bluetooth.BluetoothDevice"
                }
                if (profileMethod != null) {
                    val ok = profileMethod.invoke(profile, device, source) as? Boolean ?: false
                    if (ok) return true
                }
            } catch (t: Throwable) {
                Log.w(TAG, "A2DP profile setActiveDevice failed", t)
            }
        }
        val adapterMethod = method ?: return false
        // ACTIVE_DEVICE_AUDIO is 0 on Android 14/15/17. Try ALL (2) only if the
        // audio-only call returns false, for vendor implementations that expect it.
        for (profiles in intArrayOf(0, 2)) {
            try {
                val ok = adapterMethod.invoke(adapter, device, profiles, source) as? Boolean ?: false
                if (ok) return true
            } catch (t: Throwable) {
                Log.w(TAG, "setActiveDevice failed for profiles=$profiles", t)
            }
        }
        return false
    }

    fun isA2dpConnected(address: String): Boolean {
        if (!available) return false
        return try {
            profileConnectedDevices().any { matchesAddress(addressOf(it), address) } ||
                matchesAddress(activeA2dpAddress(), address)
        } catch (_: Throwable) {
            false
        }
    }

    /** Current A2DP active device from the Bluetooth profile (not AudioPolicy). */
    fun activeA2dpAddress(): String? {
        if (!available) return null
        ensureA2dpProfile()
        val profile = a2dpProfile ?: return null
        val src = source ?: return null
        return try {
            val method = profile.javaClass.methods.firstOrNull {
                it.name == "getActiveDevice" && it.parameterCount == 1
            } ?: return null
            val device = method.invoke(profile, src) ?: return null
            addressOf(device)
        } catch (_: Throwable) {
            null
        }
    }

    fun shutdown() {
        try {
            val mgr = manager
            val cb = managerCallback
            if (mgr != null && cb != null) {
                mgr.javaClass.methods.firstOrNull {
                    it.name == "unregisterAdapter" && it.parameterCount == 1
                }?.invoke(mgr, cb)
            }
        } catch (_: Throwable) {
        }
        manager = null
        managerCallback = null
        adapter = null
        source = null
        a2dpProfile = null
        nextProfileAttemptAt = 0L
        managerCallbackBinder = null
        initialized = false
        available = false
    }

    private fun ensureA2dpProfile() {
        if (a2dpProfile != null || !available) return
        val now = SystemClock.uptimeMillis()
        if (now < nextProfileAttemptAt) return
        nextProfileAttemptAt = now + PROFILE_RETRY_MS
        val adapter = adapter ?: return
        try {
            val cbIface = Class.forName("android.bluetooth.IBluetoothProfileCallback")
            val queue = ArrayBlockingQueue<Any>(2)
            val replyBinder = ProfileReplyBinder(queue)
            val callback = Proxy.newProxyInstance(
                cbIface.classLoader,
                arrayOf(cbIface)
            ) { _, method, args ->
                when (method.name) {
                    "asBinder" -> replyBinder
                    "getProfileReply" -> {
                        (args?.getOrNull(0) as? IBinder)?.let { queue.offer(it) }
                        null
                    }
                    "toString" -> "IBluetoothProfileCallback"
                    "hashCode" -> System.identityHashCode(replyBinder)
                    "equals" -> false
                    else -> defaultValue(method.returnType)
                }
            }
            val method = adapter.javaClass.methods.firstOrNull {
                (it.name == "getProfile" || it.name == "getProfileOneway") &&
                    it.parameterCount == 2 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            } ?: return
            method.invoke(adapter, A2DP_PROFILE, callback)
            val got = queue.poll(1800, TimeUnit.MILLISECONDS) ?: return
            var obj: Any? = got
            if (got is IBinder) {
                try {
                    obj = Class.forName("android.bluetooth.IBluetoothA2dp\$Stub")
                        .getMethod("asInterface", IBinder::class.java)
                        .invoke(null, ShizukuBinderWrapper(got))
                } catch (_: Throwable) {
                    obj = got
                }
            }
            if (obj != null && obj.javaClass.methods.any { it.name == "getConnectedDevices" }) {
                a2dpProfile = obj
            }
        } catch (t: Throwable) {
            Log.w(TAG, "A2DP profile proxy unavailable; using bonded fallback", t)
        }
    }

    private fun profileConnectedDevices(): List<Any> {
        ensureA2dpProfile()
        val profile = a2dpProfile ?: return emptyList()
        val source = source
        return try {
            val method = profile.javaClass.methods.firstOrNull {
                it.name == "getConnectedDevices"
            } ?: return emptyList()
            val args: Array<Any?> = when (method.parameterCount) {
                0 -> emptyArray()
                1 -> arrayOf(source)
                else -> return emptyList()
            }
            @Suppress("UNCHECKED_CAST")
            (method.invoke(profile, *args) as? List<*>)?.filterNotNull() ?: emptyList()
        } catch (t: Throwable) {
            Log.w(TAG, "getConnectedDevices failed", t)
            emptyList()
        }
    }

    private fun bondedDevices(adapter: Any, source: Any): List<Any> {
        return try {
            @Suppress("UNCHECKED_CAST")
            (invokeFirst(adapter, "getBondedDevices", source) as? List<*>)?.filterNotNull() ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun invokeList(owner: Any, name: String, vararg args: Any?): List<Any> {
        val value = try {
            invokeMatching(owner, name, args)
        } catch (_: Throwable) {
            null
        }
        @Suppress("UNCHECKED_CAST")
        return (value as? List<*>)?.filterNotNull() ?: emptyList()
    }

    private fun invokeFirst(owner: Any, name: String, vararg args: Any?): Any? {
        return invokeMatching(owner, name, args)
    }

    private fun invokeMatching(owner: Any, name: String, args: Array<out Any?>): Any? {
        val method = owner.javaClass.methods.firstOrNull {
            it.name == name && it.parameterCount == args.size
        } ?: return null
        return method.invoke(owner, *args)
    }

    private fun addressOf(device: Any): String? {
        return try {
            device.javaClass.getMethod("getAddress").invoke(device) as? String
        } catch (_: Throwable) {
            null
        }
    }

    private fun matchesAddress(candidate: String?, target: String): Boolean {
        if (candidate.isNullOrBlank() || target.isBlank()) return false
        if (candidate.equals(target, ignoreCase = true)) return true
        val a = candidate.filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }.takeLast(4)
        val b = target.filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }.takeLast(4)
        return a.length == 4 && a.equals(b, ignoreCase = true)
    }

    private fun remoteName(adapter: Any, source: Any, device: Any, address: String): String {
        val candidates = listOf("getRemoteAlias", "getRemoteName")
        for (name in candidates) {
            val method: Method = adapter.javaClass.methods.firstOrNull {
                it.name == name
            } ?: continue
            val args: Array<Any?> = when (method.parameterCount) {
                2 -> arrayOf(device, source)
                1 -> arrayOf(device)
                else -> continue
            }
            try {
                val value = method.invoke(adapter, *args) as? String
                if (!value.isNullOrBlank()) return value
            } catch (_: Throwable) {
            }
        }
        for (name in listOf("getName", "getAlias")) {
            try {
                val value = device.javaClass.getMethod(name).invoke(device) as? String
                if (!value.isNullOrBlank()) return value
            } catch (_: Throwable) {
            }
        }
        return "蓝牙耳机 ${address.takeLast(5)}"
    }

    private fun isClassicConnected(adapter: Any, source: Any, device: Any): Boolean {
        return try {
            val method = adapter.javaClass.methods.firstOrNull {
                it.name == "isConnected" &&
                    it.parameterCount == 3 &&
                    it.parameterTypes[0].name == "android.bluetooth.BluetoothDevice"
            } ?: return false
            method.invoke(adapter, device, source, 1) as? Boolean ?: false
        } catch (_: Throwable) {
            false
        }
    }

    private fun looksLikeAudio(adapter: Any, source: Any, device: Any, address: String): Boolean {
        val uuids = try {
            val method = adapter.javaClass.methods.firstOrNull {
                it.name == "getRemoteUuids" && it.parameterCount == 2
            }
            method?.invoke(adapter, device, source)
        } catch (_: Throwable) {
            null
        }
        if (uuids is List<*> && uuids.isNotEmpty()) {
            val text = uuids.joinToString(" ").lowercase()
            return text.contains("0000110b") || text.contains("0000110d") || text.contains("0000110c")
        }
        val major = try {
            val btClass = device.javaClass.getMethod("getBluetoothClass").invoke(device)
            (btClass?.javaClass?.getMethod("getMajorDeviceClass")?.invoke(btClass) as? Int)
        } catch (_: Throwable) {
            null
        }
        // AUDIO_VIDEO (0x0400) or UNCATEGORIZED (0x1F00, seen on LE-Audio capable
        // headsets that also expose classic A2DP). Exclude wearables/phones.
        return major == null || major == 0x0400 || major == 0x1F00
    }

    private fun defaultValue(type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Short::class.javaPrimitiveType -> 0.toShort()
        Byte::class.javaPrimitiveType -> 0.toByte()
        Char::class.javaPrimitiveType -> '\u0000'
        Float::class.javaPrimitiveType -> 0f
        Double::class.javaPrimitiveType -> 0.0
        Void.TYPE -> null
        else -> null
    }

    private inner class ProfileReplyBinder(
        private val queue: ArrayBlockingQueue<Any>
    ) : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == TRANSACTION_GET_PROFILE_REPLY) {
                data.enforceInterface("android.bluetooth.IBluetoothProfileCallback")
                val binder = data.readStrongBinder()
                if (binder != null) queue.offer(binder)
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private class ManagerCallbackBinder : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            try {
                data.enforceInterface("android.bluetooth.IBluetoothManagerCallback")
                if (code == 1) data.readStrongBinder()
            } catch (_: Throwable) {
                return false
            }
            return true
        }
    }

    companion object {
        private const val TAG = "AudioDeckBtRoute"
        private const val A2DP_PROFILE = 2
        private const val PROFILE_RETRY_MS = 10_000L
        private const val TRANSACTION_GET_PROFILE_REPLY = 1
    }
}
