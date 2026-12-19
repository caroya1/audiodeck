package com.yxn.audiodeck.audio

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Build
import android.util.Log
import com.yxn.audiodeck.core.ActivePlayer
import com.yxn.audiodeck.core.AudioUiState
import com.yxn.audiodeck.core.OutputCategory
import com.yxn.audiodeck.core.OutputDevice
import com.yxn.audiodeck.core.OutputDevices
import com.yxn.audiodeck.core.RouteTarget
import com.yxn.audiodeck.core.PlaybackFilter
import com.yxn.audiodeck.core.ShizukuStatus
import com.yxn.audiodeck.core.VolumeCurve
import com.yxn.audiodeck.data.AppPrefs
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Owns the single-process privileged bridge. AudioManager/IAudioService calls that
 * need MODIFY_AUDIO_ROUTING are sent through ShizukuBinderWrapper, so the system
 * sees them as coming from Shizuku's shell identity. No second app process is used.
 */
class AudioPrivilegeClient(context: Context) {
    fun interface Listener {
        fun onAudioStateChanged(state: AudioUiState)
    }

    private data class ConfigInfo(
        val config: AudioPlaybackConfiguration,
        val piid: Int,
        val uid: Int,
        val pid: Int,
        val state: Int,
        val usage: Int,
        val sessionId: Int
    )

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val prefs = AppPrefs(appContext)
    private val bluetoothBridge = BluetoothRouteBridge()
    private val workerThread = HandlerThread("audiodeck-engine").apply { start() }
    private val worker = Handler(workerThread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()

    @Volatile
    var state: AudioUiState = AudioUiState()
        private set

    private var started = false
    private var permissionDenied = false

    // Everything below is touched only on the worker thread.
    private var audioService: Any? = null
    private var engineReady = false
    private var engineUid: Int? = null
    private var mediaStrategyId: Int = 0
    private var routeSupported = false
    private var volumeSupported = false
    private var setPreferredMethod: Method? = null
    private var setPreferredTakesList: Boolean = false
    private var clearPreferredMethod: Method? = null
    private var getPreferredMethod: Method? = null
    private var getPreferredSingleMethod: Method? = null
    private var getActiveConfigsMethod: Method? = null
    private var deviceAttributesCtor: Constructor<*>? = null
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private var deviceCallback: AudioDeviceCallback? = null
    private var modeListener: AudioManager.OnModeChangedListener? = null
    private var modeExecutor: java.util.concurrent.Executor? = null
    private var playbackCallbackRegistered = false
    private var deviceCallbackRegistered = false
    private var modeListenerRegistered = false
    private var currentStatus = ShizukuStatus.NOT_RUNNING
    private var currentDetail = "等待 Shizuku 服务"
    private var lastError: String? = null
    private var lastPlayers: List<ActivePlayer> = emptyList()
    private var targets: Map<Int, Int> = emptyMap()
    /** Only remembers a route preference made in this process so it can be cleared. Never persisted. */
    private var manualPreferred: RouteTarget? = null
    /**
     * Short-lived UI state while AudioPolicy is rebuilding its output after a
     * Bluetooth A2DP active-device switch. Never persisted and cleared as soon
     * as AudioManager reports the new effective media device.
     */
    private var optimisticBtAddress: String? = null
    private var btReconcileToken: Int = 0
    /** Set when this app may have written a media-strategy preference. */
    private var systemPreferenceMaybeSet = true
    private val lastApplied = HashMap<Int, Float>()
    private var masterVolumeInFlight = false

    private val mediaAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
        .build()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        worker.post { refreshShizukuState() }
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        worker.post { handleShizukuDead() }
    }
    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_PERMISSION) {
                permissionDenied = grantResult != PackageManager.PERMISSION_GRANTED
                worker.post { refreshShizukuState() }
            }
        }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        main.post { listener.onAudioStateChanged(state) }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun start() {
        if (started) return
        started = true
        try {
            HiddenApiBypass.addHiddenApiExemptions("")
        } catch (t: Throwable) {
            Log.w(TAG, "HiddenApiBypass init failed", t)
        }
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to register Shizuku listeners", t)
        }
        worker.post { refreshShizukuState() }
    }

    /** Called when the UI resumes, in case permission was revoked in Shizuku's manager. */
    fun refresh() {
        if (!started) {
            start()
            return
        }
        worker.post { refreshShizukuState() }
    }

    fun requestPermission() {
        main.post {
            if (!safePing()) {
                worker.post { refreshShizukuState() }
                return@post
            }
            try {
                Shizuku.requestPermission(REQUEST_PERMISSION)
            } catch (t: Throwable) {
                worker.post {
                    lastError = "无法申请 Shizuku 权限：${readable(t)}"
                    publish()
                }
            }
        }
    }

    fun setDesiredVolumes(newTargets: Map<Int, Int>) {
        worker.post {
            if (targets == newTargets) return@post
            targets = HashMap(newTargets)
            if (engineReady && volumeSupported) {
                val configs = loadConfigs()
                applyGains(configs)
                lastPlayers = extractPlayers(configs)
                publish()
            }
        }
    }

    fun setSystemMediaVolume(percent: Int) {
        worker.post {
            val max = try {
                audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            } catch (t: Throwable) {
                return@post
            }
            if (max <= 0) return@post
            val p = percent.coerceIn(0, 100)
            val index = ((p * max + 50) / 100).coerceIn(0, max)
            try {
                masterVolumeInFlight = true
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0)
                lastError = null
            } catch (t: Throwable) {
                lastError = "调节系统媒体音量失败：${readable(t)}"
            } finally {
                masterVolumeInFlight = false
            }
            publish()
        }
    }

    /** Cheap refresh used after a hardware volume key; no privileged Binder call. */
    fun refreshSystemVolume() {
        worker.postDelayed({
            val vol = try {
                audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            } catch (_: Throwable) {
                return@postDelayed
            }
            val max = try {
                audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            } catch (_: Throwable) {
                return@postDelayed
            }
            val current = state
            if (current.systemVolume == vol && current.systemVolumeMax == max) return@postDelayed
            commitState(current.copy(systemVolume = vol, systemVolumeMax = max))
        }, 80L)
    }

    fun selectOutput(device: OutputDevice, result: ((Boolean, String?) -> Unit)? = null) {
        worker.post {
            val target = RouteTarget(device.type, device.address, device.productName)
            val failure = manualSelect(target)
            postResult(result, failure == null, failure)
        }
    }

    fun followSystem(result: ((Boolean, String?) -> Unit)? = null) {
        worker.post {
            val failure = manualFollowSystem()
            postResult(result, failure == null, failure)
        }
    }

    // ---------------------------------------------------------------------
    // Shizuku lifecycle
    // ---------------------------------------------------------------------

    private fun safePing(): Boolean = try {
        Shizuku.pingBinder()
    } catch (t: Throwable) {
        false
    }

    private fun refreshShizukuState() {
        if (!safePing()) {
            teardownEngine()
            val installed = try {
                appContext.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0) != null
            } catch (_: Throwable) {
                false
            }
            publish(
                ShizukuStatus.NOT_RUNNING,
                if (installed) "Shizuku 服务未运行，请打开 Shizuku 启动服务"
                else "未检测到 Shizuku 应用，请先安装并启动 Shizuku"
            )
            return
        }
        val granted = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (t: Throwable) {
            false
        }
        if (!granted) {
            teardownEngine()
            val rationale = try {
                Shizuku.shouldShowRequestPermissionRationale()
            } catch (t: Throwable) {
                false
            }
            if (permissionDenied || rationale) {
                publish(ShizukuStatus.DENIED, "未获得 Shizuku 授权，点按下方按钮重新申请")
            } else {
                publish(ShizukuStatus.NEEDS_PERMISSION, "需要授权声控台使用 Shizuku")
            }
            return
        }
        if (engineReady) {
            refreshAll(applyGains = false)
        } else {
            initEngine()
        }
    }

    private fun handleShizukuDead() {
        teardownEngine()
        permissionDenied = false
        publish(ShizukuStatus.NOT_RUNNING, "Shizuku 服务已断开，等待重新启动")
    }

    private fun initEngine() {
        try {
            HiddenApiBypass.addHiddenApiExemptions("")
        } catch (_: Throwable) {
        }
        try {
            val raw = getAudioBinder()
                ?: throw IllegalStateException("无法取得 audio 系统服务")
            val wrapped = ShizukuBinderWrapper(raw)
            val service = Class.forName("android.media.IAudioService\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, wrapped)
                ?: throw IllegalStateException("IAudioService.asInterface 返回空")
            audioService = service
            val methods = service.javaClass.methods

            val returnsStatus = { type: Class<*> ->
                type == Int::class.javaPrimitiveType || type == Int::class.javaObjectType ||
                    type == Boolean::class.javaPrimitiveType || type == Boolean::class.javaObjectType
            }
            val intParam = { type: Class<*> ->
                type == Int::class.javaPrimitiveType || type == Int::class.javaObjectType
            }
            getActiveConfigsMethod = methods.firstOrNull {
                it.name == "getActivePlaybackConfigurations" &&
                    it.parameterCount == 0 &&
                    List::class.java.isAssignableFrom(it.returnType)
            }

            val listSetter = methods.firstOrNull {
                it.name == "setPreferredDevicesForStrategy" &&
                    it.parameterCount == 2 &&
                    intParam(it.parameterTypes[0]) &&
                    List::class.java.isAssignableFrom(it.parameterTypes[1]) &&
                    returnsStatus(it.returnType)
            }
            val singleSetter = methods.firstOrNull {
                (it.name == "setPreferredDevicesForStrategy" || it.name == "setPreferredDeviceForStrategy") &&
                    it.parameterCount == 2 &&
                    intParam(it.parameterTypes[0]) &&
                    it.parameterTypes[1].name == "android.media.AudioDeviceAttributes" &&
                    returnsStatus(it.returnType)
            }
            if (listSetter != null) {
                setPreferredMethod = listSetter
                setPreferredTakesList = true
            } else if (singleSetter != null) {
                setPreferredMethod = singleSetter
                setPreferredTakesList = false
            }

            val clearNames = listOf(
                "removePreferredDevicesForStrategy",
                "clearPreferredDevicesForStrategy",
                "removePreferredDeviceForStrategy",
                "clearPreferredDeviceForStrategy"
            )
            clearPreferredMethod = clearNames.firstNotNullOfOrNull { name ->
                methods.firstOrNull {
                    it.name == name &&
                        it.parameterCount == 1 &&
                        intParam(it.parameterTypes[0]) &&
                        returnsStatus(it.returnType)
                }
            }
            getPreferredMethod = methods.firstOrNull {
                (it.name == "getPreferredDevicesForStrategy" || it.name == "getPreferredDeviceForStrategy") &&
                    it.parameterCount == 1 &&
                    intParam(it.parameterTypes[0]) &&
                    List::class.java.isAssignableFrom(it.returnType)
            }
            getPreferredSingleMethod = methods.firstOrNull {
                (it.name == "getPreferredDeviceForStrategy" || it.name == "getPreferredDevicesForStrategy") &&
                    it.parameterCount == 1 &&
                    intParam(it.parameterTypes[0]) &&
                    it.returnType.name == "android.media.AudioDeviceAttributes"
            }

            deviceAttributesCtor = try {
                Class.forName("android.media.AudioDeviceAttributes").getConstructor(
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    String::class.java
                )
            } catch (t: Throwable) {
                Log.w(TAG, "AudioDeviceAttributes constructor unavailable", t)
                null
            }

            routeSupported = setPreferredMethod != null &&
                clearPreferredMethod != null &&
                (getPreferredMethod != null || getPreferredSingleMethod != null) &&
                deviceAttributesCtor != null
            volumeSupported = getActiveConfigsMethod != null
            mediaStrategyId = resolveMediaStrategyId() ?: 0
            engineUid = try {
                Shizuku.getUid()
            } catch (t: Throwable) {
                null
            }
            if (!routeSupported) {
                lastError = "当前系统未暴露可用的媒体路由接口"
            } else if (!volumeSupported) {
                lastError = "当前系统未暴露活动播放器接口"
            } else {
                lastError = null
            }
            bluetoothBridge.initialize()
            if (routeSupported && prefs.legacyPinCleanupPending) {
                try {
                    if (invokeClearPreferred() == 0) {
                        prefs.legacyPinCleanupPending = false
                        systemPreferenceMaybeSet = false
                    }
                } catch (_: Throwable) {
                }
            }
            val stalePreferred = manualPreferred
            if (routeSupported && stalePreferred != null && findLiveDevice(stalePreferred) == null) {
                clearStaleManualPreference()
            }

            engineReady = true
            permissionDenied = false
            lastApplied.clear()
            registerAudioCallbacks()
            refreshAll(applyGains = true)
        } catch (t: Throwable) {
            teardownEngine()
            lastError = readable(t)
            publish(ShizukuStatus.API_ERROR, "连接特权音频接口失败：${readable(t)}")
        }
    }

    private fun teardownEngine() {
        clearBluetoothOptimism()
        bluetoothBridge.shutdown()
        unregisterAudioCallbacks()
        engineReady = false
        audioService = null
        routeSupported = false
        volumeSupported = false
        setPreferredMethod = null
        clearPreferredMethod = null
        getPreferredMethod = null
        getPreferredSingleMethod = null
        getActiveConfigsMethod = null
        deviceAttributesCtor = null
        lastPlayers = emptyList()
        lastApplied.clear()
        mediaStrategyId = 0
    }

    private fun registerAudioCallbacks() {
        if (volumeSupported) {
            try {
                val cb = object : AudioManager.AudioPlaybackCallback() {
                    override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
                        if (!engineReady) return
                        val fresh = loadConfigs()
                        applyGains(fresh)
                        lastPlayers = extractPlayers(fresh)
                        publish()
                    }
                }
                playbackCallback = cb
                audioManager.registerAudioPlaybackCallback(cb, worker)
                playbackCallbackRegistered = true
            } catch (t: Throwable) {
                volumeSupported = false
                lastError = "注册播放监听失败：${readable(t)}"
            }
        }
        try {
            val cb = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    if (!engineReady) return
                    publishSoon()
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    if (!engineReady) return
                    handleDevicesRemoved(removedDevices)
                    publishSoon()
                }
            }
            deviceCallback = cb
            audioManager.registerAudioDeviceCallback(cb, worker)
            deviceCallbackRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "registerAudioDeviceCallback failed", t)
        }
        try {
            val listener = AudioManager.OnModeChangedListener { mode ->
                if (!engineReady) return@OnModeChangedListener
                publishSoon()
            }
            val executor = java.util.concurrent.Executor { command -> worker.post(command) }
            modeListener = listener
            modeExecutor = executor
            audioManager.addOnModeChangedListener(executor, listener)
            modeListenerRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "addOnModeChangedListener failed", t)
        }
    }

    private fun unregisterAudioCallbacks() {
        if (playbackCallbackRegistered) {
            try {
                playbackCallback?.let { audioManager.unregisterAudioPlaybackCallback(it) }
            } catch (_: Throwable) {
            }
            playbackCallbackRegistered = false
        }
        if (deviceCallbackRegistered) {
            try {
                deviceCallback?.let { audioManager.unregisterAudioDeviceCallback(it) }
            } catch (_: Throwable) {
            }
            deviceCallbackRegistered = false
        }
        if (modeListenerRegistered) {
            try {
                modeListener?.let { audioManager.removeOnModeChangedListener(it) }
            } catch (_: Throwable) {
            }
            modeListenerRegistered = false
        }
        playbackCallback = null
        deviceCallback = null
        modeListener = null
        modeExecutor = null
    }

    // ---------------------------------------------------------------------
    // Per-app playback volume
    // ---------------------------------------------------------------------

    private fun loadConfigs(): List<AudioPlaybackConfiguration> {
        val service = audioService ?: return emptyList()
        val method = getActiveConfigsMethod ?: return emptyList()
        return try {
            @Suppress("UNCHECKED_CAST")
            (method.invoke(service) as? List<AudioPlaybackConfiguration>) ?: emptyList()
        } catch (t: Throwable) {
            lastError = "读取活动播放器失败：${readable(t)}"
            emptyList()
        }
    }

    private fun readConfig(config: AudioPlaybackConfiguration): ConfigInfo? {
        return try {
            val uid = callInt(config, "getClientUid")
            val pid = callInt(config, "getClientPid")
            val state = callInt(config, "getPlayerState")
            val piid = callInt(config, "getPlayerInterfaceId")
            val sessionId = try {
                callInt(config, "getSessionId")
            } catch (_: Throwable) {
                -1
            }
            val attrs = config.javaClass.getMethod("getAudioAttributes").invoke(config) as? AudioAttributes
            ConfigInfo(config, piid, uid, pid, state, attrs?.usage ?: 0, sessionId)
        } catch (t: Throwable) {
            lastError = "读取播放器信息失败：${readable(t)}"
            null
        }
    }

    private fun extractPlayers(configs: List<AudioPlaybackConfiguration>): List<ActivePlayer> {
        val result = ArrayList<ActivePlayer>()
        for (config in configs) {
            val info = readConfig(config) ?: continue
            if (!PlaybackFilter.isEligible(info.uid, info.usage, info.state)) continue
            result.add(ActivePlayer(info.piid, info.uid, info.pid, info.state, info.usage, info.sessionId))
        }
        return result.sortedWith(compareBy<ActivePlayer> { it.uid }.thenBy { it.piid })
    }

    private fun applyGains(configs: List<AudioPlaybackConfiguration>) {
        val infos = configs.mapNotNull { readConfig(it) }
        // Keep the cache while a player is merely STOPPED/IDLE/PAUSED-filtered.
        // Only forget players that disappeared from the active configuration list.
        val presentPiids = infos.mapTo(HashSet()) { it.piid }
        val stale = lastApplied.keys.filter { it !in presentPiids }
        for (piid in stale) lastApplied.remove(piid)

        for (info in infos) {
            val percent = targets[info.uid]
            val eligible = PlaybackFilter.isEligible(info.uid, info.usage, info.state)
            if (eligible && percent != null && VolumeCurve.shouldOverride(percent)) {
                val gain = VolumeCurve.gainForPercent(percent)
                if (lastApplied[info.piid] != gain) {
                    if (setPlayerVolume(info.config, gain)) {
                        lastApplied[info.piid] = gain
                    }
                }
            } else {
                val previous = lastApplied[info.piid]
                if (previous != null && previous != 1f) {
                    if (setPlayerVolume(info.config, 1f)) {
                        lastApplied[info.piid] = 1f
                    }
                }
            }
        }
    }

    private fun setPlayerVolume(config: AudioPlaybackConfiguration, gain: Float): Boolean {
        return try {
            val proxy = config.javaClass.getMethod("getPlayerProxy").invoke(config)
                ?: throw IllegalStateException("player proxy 为空")
            val setter = proxy.javaClass.getMethod("setVolume", java.lang.Float.TYPE)
            setter.invoke(proxy, gain)
            true
        } catch (t: Throwable) {
            lastError = "调节应用音量失败：${readable(t)}"
            false
        }
    }

    // ---------------------------------------------------------------------
    // Media route control
    // ---------------------------------------------------------------------

    private fun resolveMediaStrategyId(): Int? {
        return try {
            val strategies = Class.forName("android.media.AudioManager")
                .getMethod("getAudioProductStrategies")
                .invoke(null) as? List<*>
            strategies?.firstNotNullOfOrNull { strategy ->
                if (strategy == null) return@firstNotNullOfOrNull null
                val supports = strategy.javaClass
                    .getMethod("supportsAudioAttributes", AudioAttributes::class.java)
                    .invoke(strategy, mediaAttributes) as? Boolean
                if (supports == true) {
                    strategy.javaClass.getMethod("getId").invoke(strategy) as? Int
                } else {
                    null
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Strategy discovery failed, using media strategy 0", t)
            null
        }
    }

    private fun invokeSetPreferred(target: RouteTarget): Int {
        val service = audioService ?: throw IllegalStateException("音频服务未连接")
        val method = setPreferredMethod ?: throw IllegalStateException("系统不支持媒体路由设置")
        val ctor = deviceAttributesCtor ?: throw IllegalStateException("AudioDeviceAttributes 不可用")
        val attr = ctor.newInstance(ROLE_OUTPUT, target.type, target.address)
        val args: Array<Any?> = if (setPreferredTakesList) {
            arrayOf(mediaStrategyId, listOf(attr))
        } else {
            arrayOf(mediaStrategyId, attr)
        }
        val result = method.invoke(service, *args)
        return statusCode(result)
    }

    private fun invokeClearPreferred(): Int {
        val service = audioService ?: throw IllegalStateException("音频服务未连接")
        val method = clearPreferredMethod ?: throw IllegalStateException("系统不支持媒体路由清除")
        val result = method.invoke(service, mediaStrategyId)
        return statusCode(result)
    }

    private fun manualSelect(target: RouteTarget): String? {
        if (!engineReady) return "Shizuku 尚未就绪"
        if (!routeSupported) return "当前系统不支持切换媒体输出"
        if (audioManager.mode != AudioManager.MODE_NORMAL) return "通话或通信中，暂不切换输出"
        return try {
            if (target.type == OutputDevices.TYPE_BLUETOOTH_A2DP && bluetoothBridge.available) {
                selectBluetoothA2dp(target)
            } else {
                selectPolicyOutput(target)
            }
        } catch (t: Throwable) {
            val message = "切换输出失败：${readable(t)}"
            lastError = message
            publish()
            message
        }
    }

    private fun selectPolicyOutput(target: RouteTarget): String? {
        clearBluetoothOptimism()
        val live = findLiveDevice(target)
        if (live == null) {
            val message = "所选输出当前不可用或已断开"
            lastError = message
            publish()
            return message
        }
        val already = effectiveState(target, live)
        if (already == true) {
            if (manualPreferred != null && manualPreferred != target) {
                clearStaleManualPreference()
            }
            lastError = null
            refreshAll(applyGains = false)
            return null
        }
        val code = invokeSetPreferred(target)
        if (code != 0) {
            if (isAlreadyTheOnlyOrEffectiveOutput(live)) {
                lastError = null
                refreshAll(applyGains = false)
                return null
            }
            val message = "系统拒绝切换输出（返回码 $code）"
            lastError = message
            publish()
            return message
        }
        manualPreferred = target
        systemPreferenceMaybeSet = true
        val confirmed = waitForEffective(target, live, 1400L)
        if (confirmed == true) {
            lastError = null
            refreshAll(applyGains = false)
            return null
        }
        val message = if (confirmed == null) {
            "已提交切换请求，但当前系统无法确认实际输出；请在“当前输出”核对"
        } else {
            "系统已接受请求，但实际输出尚未切换；请稍候查看“当前输出”"
        }
        lastError = message
        publishSoon()
        return message
    }

    private fun selectBluetoothA2dp(target: RouteTarget): String? {
        clearBluetoothOptimism()
        val headsetAddress = target.address
        val headsetName = target.name.ifBlank { headsetAddress }
        if (!bluetoothBridge.isA2dpConnected(headsetAddress)) {
            val message = "所选蓝牙耳机当前未连接（${target.name.ifBlank { target.address }}）"
            lastError = message
            publish()
            return message
        }
        // Bluetooth A2DP has its own active device. Clear any manual policy
        // preference first so it cannot override the newly active headset.
        // Once we know the strategy preference is empty we skip the extra
        // query round-trip on subsequent Bluetooth taps.
        if (systemPreferenceMaybeSet) {
            val before = queryPreferredForMedia()
            if (before != null && before.isEmpty()) {
                systemPreferenceMaybeSet = false
                manualPreferred = null
            } else {
                try {
                    val clearCode = invokeClearPreferred()
                    if (clearCode != 0 && (manualPreferred != null || before?.isNotEmpty() == true)) {
                        val message = "无法清除现有手动输出偏好（返回码 $clearCode）"
                        lastError = message
                        publish()
                        return message
                    }
                    if (clearCode == 0) {
                        manualPreferred = null
                        systemPreferenceMaybeSet = false
                    }
                } catch (t: Throwable) {
                    if (manualPreferred != null || before?.isNotEmpty() == true) {
                        val message = "无法清除现有手动输出偏好：${readable(t)}"
                        lastError = message
                        publish()
                        return message
                    }
                }
            }
        }
        if (!bluetoothBridge.setActiveA2dp(headsetAddress)) {
            val message = "系统拒绝切换蓝牙音频输出"
            lastError = message
            publish()
            return message
        }
        // setActiveA2dp() returning true means the Bluetooth stack accepted the
        // switch. Show that target at once instead of waiting for AudioPolicy
        // to rebuild; the active-device wait below only gates the success toast.
        optimisticBtAddress = headsetAddress
        val token = ++btReconcileToken
        lastError = null
        refreshAll(applyGains = false)
        publishSoon()
        // The Bluetooth layer switches first; AudioPolicy rebuilds its output
        // asynchronously. Confirm the A2DP active device quickly, show that
        // target immediately, then reconcile with AudioManager in background.
        val active = waitForBluetoothActive(headsetAddress, 2200L)
        if (active) {
            scheduleBluetoothReconcile(token, headsetAddress, 0)
            return null
        }
        val confirmed = waitForBluetoothEffective(headsetAddress, 800L)
        if (confirmed) {
            scheduleBluetoothReconcile(token, headsetAddress, 0)
            return null
        }
        clearBluetoothOptimism()
        val message = "蓝牙层未确认切换到 $headsetName；请查看“当前输出”或稍后重试"
        lastError = message
        refreshAll(applyGains = false)
        return message
    }

    private fun waitForBluetoothActive(address: String, timeoutMs: Long): Boolean {
        val deadline = android.os.SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            if (bluetoothBridge.activeA2dpAddress().equals(address, ignoreCase = true)) {
                return true
            }
            if (bluetoothOutputIsEffective(address)) return true
            if (android.os.SystemClock.uptimeMillis() >= deadline) return false
            try {
                Thread.sleep(40L)
            } catch (_: InterruptedException) {
                return false
            }
        }
    }

    private fun bluetoothOutputIsEffective(address: String): Boolean {
        val effective = effectiveMediaDevices()
        val suffix = btAddressSuffix(address)
        return effective.any {
            val category = OutputDevices.categoryFor(it.type)
            it.isSink &&
                (category == OutputCategory.BLUETOOTH || category == OutputCategory.BLE) &&
                (it.address?.toString().equals(address, ignoreCase = true) ||
                    (suffix.isNotBlank() && suffix == btAddressSuffix(it.address?.toString().orEmpty())))
        }
    }

    private fun scheduleBluetoothReconcile(token: Int, address: String, attempt: Int) {
        worker.postDelayed({
            if (token != btReconcileToken || !engineReady) return@postDelayed
            if (bluetoothOutputIsEffective(address)) {
                optimisticBtAddress = null
                refreshAll(applyGains = false)
                return@postDelayed
            }
            val stillActive = bluetoothBridge.activeA2dpAddress()
                .equals(address, ignoreCase = true)
            if (!stillActive) {
                optimisticBtAddress = null
                val message = "系统未保持蓝牙输出切换，请查看“当前输出”后重试"
                lastError = message
                refreshAll(applyGains = false)
                return@postDelayed
            }
            if (attempt < RECONCILE_ATTEMPTS) {
                scheduleBluetoothReconcile(token, address, attempt + 1)
            } else {
                optimisticBtAddress = null
                val message = "蓝牙已切换，但系统媒体输出尚未确认；请查看“当前输出”"
                lastError = message
                refreshAll(applyGains = false)
            }
        }, RECONCILE_INTERVAL_MS)
    }

    private fun clearBluetoothOptimism() {
        optimisticBtAddress = null
        btReconcileToken++
    }

    private fun waitForBluetoothEffective(address: String, timeoutMs: Long): Boolean {
        val deadline = android.os.SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            if (bluetoothOutputIsEffective(address)) {
                return true
            }
            if (android.os.SystemClock.uptimeMillis() >= deadline) return false
            try {
                Thread.sleep(120L)
            } catch (_: InterruptedException) {
                return false
            }
        }
    }

    private fun waitForEffective(target: RouteTarget, live: AudioDeviceInfo, timeoutMs: Long): Boolean? {
        val deadline = android.os.SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val state = effectiveState(target, live)
            if (state != false) return state
            if (android.os.SystemClock.uptimeMillis() >= deadline) return false
            try {
                Thread.sleep(120L)
            } catch (_: InterruptedException) {
                return false
            }
        }
    }

    /** true/false when the route can be read; null when API 32 has ambiguous outputs. */
    private fun effectiveState(target: RouteTarget, live: AudioDeviceInfo): Boolean? {
        if (Build.VERSION.SDK_INT >= 33) {
            val effective = effectiveMediaDevices()
            return effective.any {
                it.isSink && OutputDevices.sameDevice(
                    target,
                    it.type,
                    it.address?.toString().orEmpty(),
                    it.productName?.toString().orEmpty()
                )
            }
        }
        val liveCandidates = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter {
                it.isSink && OutputDevices.isMediaCandidate(it.type)
            }
        } catch (_: Throwable) {
            emptyList()
        }
        return if (liveCandidates.size == 1) liveCandidates[0].id == live.id else null
    }

    private fun manualFollowSystem(): String? {
        if (!engineReady) return "Shizuku 尚未就绪"
        if (!routeSupported) return "当前系统不支持切换媒体输出"
        if (audioManager.mode != AudioManager.MODE_NORMAL) return "通话或通信中，暂不切换输出"
        clearBluetoothOptimism()
        val before = queryPreferredForMedia()
        if (before != null && before.isEmpty()) {
            // Verified: the policy has no preferred devices for the media strategy.
            manualPreferred = null
            systemPreferenceMaybeSet = false
            lastError = null
            refreshAll(applyGains = false)
            return null
        }
        return try {
            val code = invokeClearPreferred()
            val after = queryPreferredForMedia()
            val verifiedEmpty = after != null && after.isEmpty()
            if (code == 0 && after != null && after.isNotEmpty()) {
                val message = "系统返回成功，但媒体输出偏好仍存在"
                lastError = message
                publish()
                message
            } else if (code == 0 || verifiedEmpty) {
                manualPreferred = null
                systemPreferenceMaybeSet = false
                lastError = null
                refreshAll(applyGains = false)
                publishSoon()
                null
            } else {
                val message = if (after == null) {
                    "恢复系统默认失败：无法确认手动输出偏好是否已清除（返回码 $code）"
                } else {
                    "恢复系统默认失败（返回码 $code）"
                }
                lastError = message
                publish()
                message
            }
        } catch (t: Throwable) {
            val message = "恢复系统默认失败：${readable(t)}"
            lastError = message
            publish()
            message
        }
    }

    private fun handleDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
        val pref = manualPreferred ?: return
        val removed = removedDevices?.any {
            OutputDevices.sameDevice(
                pref,
                it.type,
                it.address?.toString().orEmpty(),
                it.productName?.toString().orEmpty()
            )
        } == true
        if (removed || findLiveDevice(pref) == null) {
            clearStaleManualPreference()
        }
    }

    private fun clearStaleManualPreference() {
        if (manualPreferred == null || !engineReady || !routeSupported) return
        try {
            if (invokeClearPreferred() == 0) {
                manualPreferred = null
                systemPreferenceMaybeSet = false
            }
        } catch (_: Throwable) {
        }
    }

    private fun publishSoon() {
        publish()
        if (!engineReady) return
        worker.postDelayed({ if (engineReady) publish() }, 220L)
    }

    private fun isAlreadyTheOnlyOrEffectiveOutput(live: AudioDeviceInfo): Boolean {
        val target = RouteTarget(
            live.type,
            live.address?.toString().orEmpty(),
            live.productName?.toString().orEmpty()
        )
        val effective = effectiveMediaDevices()
        if (effective.any {
                OutputDevices.sameDevice(
                    target,
                    it.type,
                    it.address?.toString().orEmpty(),
                    it.productName?.toString().orEmpty()
                )
            }) {
            return true
        }
        val liveCandidates = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter {
                it.isSink && OutputDevices.isMediaCandidate(it.type)
            }
        } catch (_: Throwable) {
            emptyList()
        }
        return liveCandidates.size == 1 && liveCandidates[0].id == live.id
    }

    /** null means the query itself failed, which must not be treated as "empty". */
    private fun queryPreferredForMedia(): List<Any>? {
        if (!engineReady || !routeSupported) return null
        val method = getPreferredMethod
        val singleMethod = getPreferredSingleMethod
        val service = audioService ?: return null
        return try {
            if (method != null) {
                (method.invoke(service, mediaStrategyId) as? List<*>)?.filterNotNull()?.map { it as Any }
            } else if (singleMethod != null) {
                val value = singleMethod.invoke(service, mediaStrategyId)
                if (value == null) emptyList() else listOf(value as Any)
            } else {
                null
            }
        } catch (t: Throwable) {
            lastError = "读取系统媒体输出偏好失败：${readable(t)}"
            null
        }
    }

    private fun findLiveDevice(target: RouteTarget): AudioDeviceInfo? {
        return try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { device ->
                device.isSink && OutputDevices.sameDevice(
                    target,
                    device.type,
                    device.address?.toString().orEmpty(),
                    device.productName?.toString().orEmpty()
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    // ---------------------------------------------------------------------
    // Snapshot publishing
    // ---------------------------------------------------------------------

    private fun refreshAll(applyGains: Boolean) {
        if (!engineReady) return
        currentStatus = ShizukuStatus.READY
        currentDetail = buildString {
            append("Shizuku 已连接 · 单进程 Binder 代理就绪")
            if (!routeSupported || !volumeSupported) append(" · 部分能力不可用")
        }
        val configs = if (volumeSupported) loadConfigs() else emptyList()
        if (applyGains) applyGains(configs)
        lastPlayers = extractPlayers(configs)
        publish()
    }

    private fun buildOutputs(): Pair<List<OutputDevice>, List<String>> {
        val connected = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        } catch (_: Throwable) {
            emptyList()
        }
        val effective = effectiveMediaDevices()
        val effectiveKeys = effective.map { identity(it.type, it.address?.toString().orEmpty(), it.productName?.toString().orEmpty()) }
        val connectedOutputs = connected.mapNotNull { d ->
            if (!d.isSink) return@mapNotNull null
            val category = OutputDevices.categoryFor(d.type) ?: return@mapNotNull null
            val address = d.address?.toString().orEmpty()
            val productName = d.productName?.toString().orEmpty()
            val key = identity(d.type, address, productName)
            OutputDevice(
                id = d.id,
                type = d.type,
                address = address,
                productName = productName,
                key = OutputDevices.deviceKey(d.type, address, productName),
                label = OutputDevices.labelFor(d.type, productName),
                category = category,
                isEffective = key in effectiveKeys
            )
        }.toMutableList()
        // AudioManager omits A2DP headsets that are connected as the Bluetooth
        // fallback (for example a second pair while another pair is active).
        // Merge those from the privileged Bluetooth bridge so every connected
        // headset can be selected.
        // Match Bluetooth rows by normalized address suffix rather than the full
        // string: some Android 17 builds expose the same headset once through
        // AudioManager with the real MAC and once through the Bluetooth profile
        // with a differently prefixed address. Identical last 5 hex digits are
        // the same headset; keeping one row prevents selecting a phantom copy.
        val knownBtSuffixes = connectedOutputs
            .filter { it.category == OutputCategory.BLUETOOTH || it.category == OutputCategory.BLE }
            .map { btAddressSuffix(it.address) }
            .filter { it.isNotBlank() }
            .toMutableSet()
        for (headset in bluetoothBridge.connectedHeadsets()) {
            if (headset.address.isBlank()) continue
            val suffix = btAddressSuffix(headset.address)
            if (suffix.isBlank() || !knownBtSuffixes.add(suffix)) continue
            connectedOutputs.add(
                OutputDevice(
                    id = -(kotlin.math.abs(headset.address.hashCode()) + 1),
                    type = OutputDevices.TYPE_BLUETOOTH_A2DP,
                    address = headset.address,
                    productName = headset.name,
                    key = OutputDevices.deviceKey(
                        OutputDevices.TYPE_BLUETOOTH_A2DP,
                        headset.address,
                        headset.name
                    ),
                    label = OutputDevices.labelFor(
                        OutputDevices.TYPE_BLUETOOTH_A2DP,
                        headset.name
                    ),
                    category = OutputCategory.BLUETOOTH,
                    isEffective = identity(
                        OutputDevices.TYPE_BLUETOOTH_A2DP,
                        headset.address,
                        headset.name
                    ) in effectiveKeys
                )
            )
        }
        connectedOutputs.sortWith(compareBy<OutputDevice> { it.category.order }.thenBy { it.label })
        val optimistic = optimisticBtAddress
        val routedOutputs = if (optimistic != null) {
            val optimisticSuffix = btAddressSuffix(optimistic)
            connectedOutputs.map { device ->
                if (device.category == OutputCategory.BLUETOOTH || device.category == OutputCategory.BLE) {
                    device.copy(
                        isEffective = device.address.equals(optimistic, ignoreCase = true) ||
                            (optimisticSuffix.isNotBlank() &&
                                optimisticSuffix == btAddressSuffix(device.address))
                    )
                } else {
                    device.copy(isEffective = false)
                }
            }
        } else {
            connectedOutputs
        }
        // API 32 emulators cannot query the effective route. If there is exactly
        // one candidate sink, that sink is necessarily what media can play on.
        val outputs = if (optimistic == null && effectiveKeys.isEmpty() && connectedOutputs.size == 1) {
            connectedOutputs.map { it.copy(isEffective = true) }
        } else {
            routedOutputs
        }
        val labels = outputs.filter { it.isEffective }.map { it.label }.distinct()
        return outputs to labels
    }

    private fun identity(type: Int, address: String, name: String): String = "$type|${address.uppercase()}"

    private fun btAddressSuffix(address: String): String =
        // Android 17 may expose the AudioManager address with a masked prefix
        // ("XX:XX:XX:XX:1D:CD") while the Bluetooth profile returns the real
        // MAC. The final four hex digits are the stable visible identity, so
        // use those to merge duplicate rows from the two sources.
        address.filter {
            it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
        }.takeLast(4).uppercase()

    /** Public API 33+. Older test emulators simply have no effective-route labels. */
    private fun effectiveMediaDevices(): List<AudioDeviceInfo> {
        if (Build.VERSION.SDK_INT < 33) return emptyList()
        return try {
            audioManager.getAudioDevicesForAttributes(mediaAttributes)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun publish(
        status: ShizukuStatus = currentStatus,
        detail: String = currentDetail
    ) {
        if (status != currentStatus || detail != currentDetail) {
            currentStatus = status
            currentDetail = detail
        }
        val ready = status == ShizukuStatus.READY && engineReady
        val (outputs, effectiveLabels) = if (ready) buildOutputs() else emptyList<OutputDevice>() to emptyList()
        val sysVol = try {
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        } catch (_: Throwable) {
            0
        }
        val sysMax = try {
            audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        } catch (_: Throwable) {
            0
        }
        val newState = AudioUiState(
            status = status,
            statusDetail = detail,
            engineUid = if (ready) engineUid else null,
            routeSupported = ready && routeSupported,
            bluetoothRouteSupported = ready && bluetoothBridge.available,
            volumeSupported = ready && volumeSupported,
            mediaStrategyId = if (ready) mediaStrategyId else null,
            outputs = outputs,
            effectiveLabels = effectiveLabels,
            players = if (ready) lastPlayers else emptyList(),
            systemVolume = sysVol,
            systemVolumeMax = sysMax,
            audioMode = try {
                audioManager.mode
            } catch (_: Throwable) {
                AudioManager.MODE_NORMAL
            },
            lastError = lastError
        )
        commitState(newState)
    }

    private fun commitState(newState: AudioUiState) {
        if (newState == state) return
        state = newState
        main.post {
            val snapshot = state
            for (listener in listeners) listener.onAudioStateChanged(snapshot)
        }
    }

    // ---------------------------------------------------------------------
    // Reflection helpers
    // ---------------------------------------------------------------------

    private fun getAudioBinder(): IBinder? {
        val sm = Class.forName("android.os.ServiceManager")
        val m = sm.getMethod("getService", String::class.java)
        return m.invoke(null, "audio") as? IBinder
    }

    private fun callInt(target: Any, name: String): Int {
        val value = target.javaClass.getMethod(name).invoke(target) as Number
        return value.toInt()
    }

    private fun statusCode(result: Any?): Int = when (result) {
        is Number -> result.toInt()
        is Boolean -> if (result) 0 else -1
        null -> throw IllegalStateException("音频服务返回空状态")
        else -> throw IllegalStateException("音频服务返回未知状态类型：${result.javaClass.name}")
    }

    private fun postResult(callback: ((Boolean, String?) -> Unit)?, ok: Boolean, message: String?) {
        if (callback == null) return
        main.post { callback(ok, message) }
    }

    private fun readable(t: Throwable): String {
        var cur: Throwable = t
        while (cur is InvocationTargetException && cur.targetException != null) {
            cur = cur.targetException
        }
        val msg = cur.message
        return if (msg.isNullOrBlank()) cur.javaClass.simpleName else "${cur.javaClass.simpleName}: $msg"
    }

    companion object {
        private const val TAG = "AudioDeck"
        private const val REQUEST_PERMISSION = 1001
        private const val ROLE_OUTPUT = 2
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val RECONCILE_ATTEMPTS = 24
        private const val RECONCILE_INTERVAL_MS = 200L
        @Suppress("unused")
        private const val LAST_UNUSED = ""
    }
}
