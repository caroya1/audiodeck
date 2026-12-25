# 架构说明

本文描述 AudioDeck（声控台）final12 的运行时结构、关键数据流和失败降级策略。项目位于 `E:\AudioDeck`，包名 `com.yxn.audiodeck`。

## 1. 设计目标与边界

**目标**

- 用尽量少的常驻组件提供三件事：媒体输出切换、每应用独立音量、可选的音量键快捷面板。
- 不联网、不保存“输出偏好/首选设备”，不在后台重放用户之前的输出选择。
- 在 Android 17 真机上处理 AudioManager 看不到的“已连接但非 active”的蓝牙 A2DP 耳机（如 Clip2）。
- 没有特权、没有蓝牙硬件或旧系统时安全降级，不影响基本音频与系统 UI。

**非目标**

- 不修改通话、铃声、闹钟路由；仅处理媒体。
- 不做跨系统的通用音频插件，不兼容未适配的隐藏 API/ROM。
- 不承诺任意设备上零延迟切换；A2DP 重配由系统蓝牙栈决定。

## 2. 模块分层

```
app/src/main/java/com/yxn/audiodeck/
├── AudioDeckApp.kt                 应用入口：持有单例 AudioPrivilegeClient
├── MainActivity.kt                 声控台主界面、权限引导、应用音量、诊断
├── core/                           纯 Kotlin 逻辑，可在 JVM 单测直接覆盖
│   ├── Models.kt                   UI 状态、输出设备、RouteTarget、播放器模型
│   ├── OutputDevices.kt            输出类型分类、标签、设备身份匹配
│   ├── PlaybackFilter.kt           哪些播放器属于“用户可听媒体”
│   ├── VolumeCurve.kt              感知音量百分比→增益曲线
│   └── VolumeKeyGate.kt            音量键状态机（无 Android 依赖）
├── data/AppPrefs.kt                SharedPreferences：每应用音量/常驻开关/旧 pin 清理
├── audio/
│   ├── AudioPrivilegeClient.kt     Shizuku 音频/路由/播放器接口与状态机（单后台线程）
│   └── BluetoothRouteBridge.kt     可选蓝牙 A2DP profile 桥接（隐藏 Binder API）
└── service/
    ├── MixerService.kt             前台常驻服务与通知
    ├── MixerTileService.kt         快速设置磁贴
    ├── BootReceiver.kt             开机/升级恢复服务
    ├── VolumeKeyAccessibilityService.kt  硬件音量键入口与按键决策
    ├── VolumeKeyOverlayController.kt     快捷面板窗口、渲染、交互与计时
    ├── OverlayRootView.kt          全屏遮罩、外点/内点/返回处理
    └── MaxHeightScrollView.kt      限制面板高度、支持滚动
```

依赖方向：UI/Service 只通过 `AudioPrivilegeClient` 的公开方法与 `AudioUiState` 交互；`core` 不依赖 Android 框架；`BluetoothRouteBridge` 只被 `AudioPrivilegeClient` 调用。

## 3. 运行时组件

### 3.1 `AudioPrivilegeClient`（音频引擎）

- 进程内单例，由 `AudioDeckApp` 创建，内部用单一 `HandlerThread("audiodeck-engine")` 串行执行 Shizuku/音频操作，向主线程 `Handler` 发布不可变 `AudioUiState`。
- Shizuku 采用单进程 `ShizukuBinderWrapper` 直接转发 Binder 事务，不注册 UserService；启动时检测权限/服务、发现媒体策略并缓存反射 Method。
- 公开能力：输出列表与有效输出、输出选择/恢复系统默认、每应用目标音量、系统媒体音量、播放器快照、Shizuku 生命周期与状态监听。
- `AudioUiState` 只包含当前实际输出、设备列表、播放器、音量、接口可用性与最近错误；**没有 pin/首选/待确认字段**。
- 发布状态前在引擎线程上构建新快照再提交，UI/通知/无障碍控制器都消费同一份状态，避免各自推断路由。

### 3.2 媒体输出构建

`buildOutputs()` 的数据来源：

1. `AudioManager.getDevices(GET_DEVICES_OUTPUTS)`：当前可见 sink，按 `OutputCategory` 分类、排序并生成展示标签。
2. `AudioManager.getAudioDevicesForAttributes(mediaAttributes)`（API 33+）：实际生效的媒体输出，生成 `type|address` 等身份键，决定 `isEffective` 与“当前实际输出”。
3. `BluetoothRouteBridge.connectedHeadsets()`：补充 AudioManager 不可见的已连接 A2DP fallback 耳机。
4. API 32 无有效路由查询时，如果只有一个候选 sink，将其视为当前输出（供模拟器/旧设备降级）。

**蓝牙去重**：同一耳机可能同时来自 AudioManager（地址前缀可能被系统脱敏为 `XX:XX:XX:XX:1D:CD`）和蓝牙 profile（真实完整 MAC）。统一取地址中十六进制字符的**末 4 位**作为可见身份，合并成一行；设备身份匹配、乐观高亮和实际路由确认同样按此规则，避免出现两行 X4/Clip2 或“点当前项匹配不到”。

### 3.3 `BluetoothRouteBridge`（多 A2DP 设备）

- 通过反射使用 Android 17 的隐藏蓝牙接口；调用链：`IBluetoothManager.registerAdapter(callback)` → 得到 `IBluetooth` raw binder → `ShizukuBinderWrapper` 包装 → `getProfileOneway/getProfile(A2DP, callback)` → 回调返回 A2DP raw binder → 再次包装并 `IBluetoothA2dp.Stub.asInterface`。
- 为什么必须直接走蓝牙层：AudioPolicy 只为 **active** 的 A2DP 耳机建立 `bt_a2dp_out` sink，fallback 已连接的 Clip2 不在 AudioManager 列表里，也无法用 `setPreferredDevicesForStrategy` 固定出来。切换 active 必须调用 A2DP profile 的 `setActiveDevice(BluetoothDevice, AttributionSource)`，由蓝牙栈触发 `handleBluetoothActiveDeviceChanged`，AudioPolicy 随后重建媒体路由。
- 回调使用真实 `Binder.onTransact` 接收 `getProfileReply(IBinder)`，确保跨进程回调可以投递；manager 回调使用稳定的 Binder 实例以便正确注销。
- `AttributionSource` 使用 Shizuku 实际 UID/包名（真机 uid 2000 / `com.android.shell`），调用身份与传入 source 一致，避免蓝牙服务按 app uid 校验 `BLUETOOTH_CONNECT` 失败。
- 设备名优先 `getRemoteAlias`，其次 `getRemoteName`；失败时退回地址尾号。
- 初始化或调用失败只让 `bluetoothRouteSupported=false`，其余音频能力保持工作；不申请 `BLUETOOTH_CONNECT` 运行时权限。

### 3.4 输出选择流

```
MainActivity / OverlayController
   │ ① 立即本地 pending：按钮“切换中…”，Toast/标题显示“正在切换到 X…”
   ▼
AudioPrivilegeClient.selectOutput(device)  [engine thread]
   ├─ 非蓝牙：AudioService.setPreferredDevicesForStrategy(media, [AudioDeviceAttributes])
   │      └─ 轮询 effective 路由，成功才清除 pending
   └─ A2DP：必要时先清除旧策略偏好 → IBluetoothA2dp.setActiveDevice(device, source)
          ├─ 返回 true：立即写乐观目标（optimisticBtAddress）并发布 UI
          ├─ 快速确认 getActiveDevice / effective 生效（40ms 轮询，上限 2.2s）
          └─ 成功后回调 MainActivity/Overlay 清除 pending
   ▼
后台核对 scheduleBluetoothReconcile：最长约 4.8s 核对 AudioManager effective；
  生效则清除乐观标记；主动设备丢失则回退并报错；超时则回退并提示查看“当前输出”
```

- 切换请求在引擎线程串行执行；UI 层在 pending 时禁用其它行/忽略面板重复点击，避免连点排队错位。
- `Toast` 使用单一引用，新提示先 `cancel()` 旧提示，所以“切换中”不会被“已切换”排队覆盖。
- 非蓝牙策略偏好只记录在本进程 `manualPreferred`，不落盘；在目标移除、启动后发现失效目标、“系统默认”时清除。`systemPreferenceMaybeSet` 用来跳过已知为空时的额外查询/清除往返，减少点击前延迟。

### 3.5 每应用音量与常驻服务

- 播放器来源为 AudioService 的活动播放配置，经 `PlaybackFilter` 只保留用户可听的媒体/游戏/导航等用途，排除系统、通话、通知、铃声、闹钟等。
- 目标百分比经 `VolumeCurve` 转成增益，由引擎应用到对应播放器；100% 表示不额外衰减/恢复默认。
- `AppPrefs` 只持久化 `vol:*`、`last:*`、`keep_alive_enabled_v1`；首次启动若检测到旧 `pin_type_v1/pin_address_v1/pin_name_v1`，删除它们并写 `legacy_pin_cleanup_pending_v1`，由引擎清除旧 AudioPolicy 偏好后移除标记。
- `MixerService` 为 `specialUse` 前台服务，保持后台自动套用并显示当前实际输出/播放状态；`MixerTileService` 提供快速设置磁贴；`BootReceiver` 负责开机/升级后恢复。

### 3.6 音量键快捷面板

**输入入口**：`VolumeKeyAccessibilityService.onKeyEvent()` 只查看音量加/减和 Back。

1. 非音量键直接放行。
2. `MainActivity.isUiVisible`（仅内存前台标志）为 true 时：隐藏可能存在的面板、清 gate、返回 false，让系统直接调音量。
3. 实时 `PowerManager.isInteractive`、`KeyguardManager.isKeyguardLocked`、`AudioManager.mode` 判断 `allowed`；不允许则一律返回 false，并清空 gate/隐藏面板。
4. 否则交给纯 Kotlin `VolumeKeyGate`，根据 `PANEL / NATIVE_ADJUST / PASS_THROUGH` 决定展示/消费/原生步进。

**状态机（final12）**

| 当前状态 | 事件 | 结果 |
|---|---|---|
| 空闲 | 第一次短按 DOWN | `PANEL`：显示/刷新面板，不调音量 |
| 面板可见 | 面板打开期间任意时刻再按 DOWN | `NATIVE_ADJUST`：隐藏面板，调用 `AudioManager.adjustStreamVolume(STREAM_MUSIC, …, FLAG_SHOW_UI)` 一步 |
| 原生模式 | 距上次原生按下的静默 ≤3000ms | `NATIVE_ADJUST`：继续原生步进 |
| 原生模式 | 静默 >3000ms 后 DOWN | 退出原生模式；作为新的一次单击 → `PANEL` |
| 面板可见 | `repeatCount>0`（长按） | `NATIVE_ADJUST`：隐藏面板并原生步进 |
| 任意不允许态 | DOWN/UP | `PASS_THROUGH`，清空全部状态，不消费 |

- 显式调用 `adjustStreamVolume` 是为了避免消费第一次按键后，面板窗口焦点切换导致系统丢弃第二下按键；原生音量条由系统显示。
- `VolumeKeyOverlayController` 负责 `TYPE_ACCESSIBILITY_OVERLAY` 全屏透明根窗口、卡片布局、无障碍语义、焦点、系统栏深浅色、触摸外点关闭不穿透、Back 只关面板、8 秒空闲隐藏（任意卡片内交互续期）、添加失败 3 秒冷却重试、`lastFailure` 诊断。
- 自适应布局：动作数 >3、存在长标签（>8 字符）或屏宽 <360dp 时单列全宽按钮；否则两列。这样双耳机多输出时不会截断名称或把中文拆行。
- 路由点击后 `pendingActionKey/pendingLabel` 立即高亮并把副标题改为“正在切换到 X… / 当前输出：…”，随后由统一 `AudioUiState` 刷新；失败时红色错误保留新空闲窗口供重试。

## 4. 数据与隐私

- **不联网**：Manifest 无网络权限；无远端统计/崩溃上报/广告 SDK。
- **屏幕内容**：无障碍服务实现 `onAccessibilityEvent` 为空，只拦截按键事件；不读取 UI 树/通知。
- **存储**：仅本应用私有 `SharedPreferences audiodeck_v1`，保存每应用音量、上次非零值、常驻开关和一次性清理标志；`allowBackup=false`、无外部存储写权限。
- **敏感值**：不保存真实设备 MAC 到磁盘，只在内存中用于当前设备匹配；文档/提交不记录 ADB serial、完整 MAC 或签名密钥。
- **签名密钥**：发布签名配置在项目外，由环境变量 `AUDIODECK_KEYSTORE_PROPERTIES` 或 `~/.android/audiodeck-release/keystore.properties` 指定；仓库不含 keystore/密码。

## 5. 失败模式与降级

| 场景 | 行为 |
|---|---|
| Shizuku 未安装/未运行/未授权 | UI 显示状态与重新授权入口；不具备特权路由/音量能力，不显示伪造输出 |
| IAudioService 反射失败/ROM 不兼容 | `routeSupported=false` 或 `volumeSupported=false`，诊断可见；不会回退成危险写操作 |
| 蓝牙 bridge 初始化失败（非 Android 17/无蓝牙/权限被拒） | `bluetoothRouteSupported=false`，只显示 AudioManager 可见输出；扬声器/系统默认仍可用 |
| A2DP 切换被蓝牙栈拒绝或超时 | 清除乐观高亮，Toast/面板显示可读错误，当前输出仍从真实 AudioManager 读取 |
| 面板窗口添加失败 | 返回 false，不吞掉按键；3 秒内不重复风暴 Toast，诊断记录最后失败 |
| 旧版本遗留 pin | 删除本地键并清理一次系统偏好；新版本不再写任何输出记忆键 |
| 进程被杀期间系统策略残留 | 应用不重放；Android 无“一次性路由”API，已作为文档/界面限制说明，不声称系统永不记住当前路由 |

更详细的历史验证数据与真机测量见 [../VERIFICATION.md](../VERIFICATION.md)；开发/构建/签名/排障见 [DEVELOPMENT.md](DEVELOPMENT.md)。
