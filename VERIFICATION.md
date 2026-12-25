# 声控台验收与验证记录（final12）

最后更新：2026-12-25 21:30（Asia/Shanghai）。2026-12-20 final12 记录保留；2026-12-25 追加工作区迁移到 `E:\AudioDeck` 后的完整重建验证（见第 6 节）。旧 final6/final4 的 pin/首选/已选叙述已整体废弃并从交付文档移除。

> 公开仓库说明：文中提到的 `test-shots/` 原始截图包含第三方 App 界面、头像及设备信息，仅保存在维护者本地验收档案，**不纳入公开仓库**。仓库中的源码、测试与文档不依赖这些图片即可复现构建与单测。

## 1. 最终交付物

| 项目 | 结论 |
|---|---|
| 构建 | `build-final12.log`：`:app:testDebugUnitTest :app:assembleDebug :app:lintRelease :app:assembleRelease` → `BUILD SUCCESSFUL in 1m 7s`，退出码 0 |
| 单元测试 | **28 tests / 0 failures / 0 errors / 0 skipped**：`CoreLogicTest` 4 + `VolumeKeyGateTest` 24（2026-12-20 更新） |
| lint | `lint-results-release.txt`：**0 errors / 52 warnings**（反射隐藏 API 的 PrivateApi 警告及既有 HardcodedText/SetTextI18n 等） |
| release APK | `app/build/outputs/apk/release/app-release.apk`，**211,298 bytes**，SHA-256 `5B491B9FEEC8227F5C652B2C5043EA03F1561DE06C718FD2B35698F55D34F8A0` |
| 签名 | `apksigner verify --verbose --print-certs`：Verifies、v2=true；DN `CN=AudioDeck, OU=Personal, O=AudioDeck, L=Local, ST=Local, C=CN`；签名密钥在项目外，仓库无 keystore/密码 |
| 真机安装 | 小米 M332BF（warsaw，HyperOS 4.0.11.0.XHPCNM / Android 17 API 37，无 root，Shizuku uid 2000）：`adb install -r` → **Success**；force-stop 后冷启动 `Status: ok / TotalTime: 123ms`；Shizuku 已连接；logcat 无 FATAL/AndroidRuntime/ClassNotFound/NoSuchMethod |
| MuMu smoke | Android 12 API 32 root `127.0.0.1:16384`：final12 `adb install -r` → Success，冷启动 `Status: ok`，MainActivity 前台，无 FATAL；媒体路由/播放器接口可用，蓝牙多设备接口不可用（预期，自动降级） |

### 1.1 测试关注点

`VolumeKeyGateTest` 已按新语义重写，覆盖：

- 默认 `idleHideMs=8000`、`nativeCooldownMs=3000`；
- 首次 DOWN/UP 消费并显示面板；
- **面板可见期间任意时刻第二下**（0ms、5s、临近 8s）均为 `NATIVE_ADJUST`，不再有 350ms 窗口漏判；
- 原生冷却内连续多次 Up/Down 步进；恰好 3000ms 仍原生，3001ms 后单按重新 `PANEL`；
- 长按 `repeatCount>0`：面板可见→隐藏并原生；面板不可见→直通；冷却过期→直通并清原生；
- `onOverlayHidden` 在原生模式保留冷却、非原生清面板；`forceHide` 全清；
- `allowed=false`（锁屏/熄屏/通话）DOWN/UP/stray release/原生中/待处理按键均直通并清状态；
- 非音量键始终直通且不改状态；自定义冷却边界。

`CoreLogicTest` 的 gate 主流程同步更新为新规则；输出设备过滤/身份匹配、播放器白名单、音量曲线保持通过。

## 2. 真机实测（本轮，Android 17 / HyperOS）

### 2.1 双蓝牙耳机枚举与去重

- 现场：手机同时连接 OPPO Enco X4（MAC 末 `4C:82`，原 active A2DP）与 OPPO Enco Clip2（MAC 末 `1D:CD`，fallback connected）。
- `dumpsys bluetooth_manager`：A2DP 两台均 `STATE_CONNECTED`，`mActiveDevice` 为当时 active 地址；AudioManager 只暴露 active 的 `bt_a2dp_out`。
- final8 首次在真机主界面同时列出 Clip2 与 X4，点击 Clip2 后 `mActiveDevice` 从 `…4C:82` → `…1D:CD`；但发现同一耳机出现两行，原因是 AudioManager 与蓝牙接口返回的 MAC 前缀不同（脱敏/表示差异）。
- final10 起按**地址末 4 位十六进制**归并；`phone-27-final10-dedup-main.png` 证明主界面仅有：系统默认、本机扬声器、听筒、OPPO Enco Clip2、OPPO Enco X4（当前）；各一行。
- final12 `phone-35-final12-installed.png` 再次确认同样 5 行，无重复 Clip2/X4。

### 2.2 实际切换、速度与反馈

- 切换调用链：Shizuku 包装的 A2DP profile `setActiveDevice(BluetoothDevice, AttributionSource)`；不再调用 AudioPolicy `setPreferredDevicesForStrategy` 去“固定”蓝牙设备。
- final8 真机实测（host 轮询，含 dumpsys 命令开销）：
  - 点 Clip2：tap → `mActiveDevice=…1D:CD` 约 **1046ms**；当时无即时反馈，主界面仍滞后。
  - final10 点 Clip2：tap 后 **427ms** 截图已显示当前输出 OPPO Enco Clip2 与“正在切换到 OPPO Enco Clip2…”；host 在 **672ms** 读到 `mActiveDevice=…1D:CD`。
- final12 点 X4 恢复原输出：tap 后 **727ms** 截图已显示“当前实际输出：OPPO Enco X4 / 当前”、提示“已切换到 OPPO Enco X4”；host 在 **932ms** 读到 `mActiveDevice=…4C:82`（含 host 轮询/dumpsys 开销）。对应 `phone-36-final12-x4-feedback.png`、`phone-37-final12-x4-after.png`。
- 当前实现：`setActiveDevice` 返回 true 后立即乐观更新 UI（目标高亮 + 当前输出 + Toast）；随后后台轮询 A2DP active / AudioManager effective 确认，最长约 5 秒；确认后清除乐观状态。`Toast` 先 cancel 旧的，再显示新结果，因此“切换中”不会压在“已切换”后面。
- 结论：**系统 A2DP/音频策略重配本身约 0.7–1.1 秒，应用无法消除；应用侧已从重复枚举耳机、重复查询/清除系统偏好改为缓存已知空偏好+直接 A2DP 切换+立即反馈**。最终 `mActiveDevice` 与界面/提示在约 0.7–0.95 秒内一致；更早的“提示滞后”来自旧 Toast 排队及等待 effective 才刷新，已在 final12 修复。

### 2.3 其他真机缺陷修复

- final10 修复 `AudioManager` 地址前缀脱敏导致无法去重：统一取末 4 位 hex；同时所有蓝牙匹配/确认/乐观高亮均按该后缀比较，避免选中当前蓝牙行时匹配失败。
- 快捷面板单列自适应：当动作数 >3、任一标签长度 >8 或屏宽 <360dp 时，不再两列硬挤，改为单列全宽按钮（修复 `phone-19` 中“OPPO Enco Cl…”截断、“本机扬声器”拆字）。MuMu 3 项短标签仍两列。
- 面板内点击反馈：`pendingActionKey/Label` 立即高亮被点项，标题下方显示“正在切换到 X… / 当前输出：…”，成功后用实际状态刷新；失败显示红色错误并保留可重试。
- 主界面：点击后立刻标记“切换中…”、禁用重复点击、Toast 立即替换；期间其它行不响应以免连续点击串行错位。
- 去掉了会显示“已请求切换…但输出尚未改变”的旧同步等待路径（正常切换改乐观反馈+后台核对）；仅在蓝牙层未确认时回退并报错。

### 2.4 音量键规则真机边界

- 真机无 root，`adb shell input keyevent` 注入的按键不经过无障碍硬件键路径，因此 final12 的实体音量键交互未能自动脚本注入回归；这一点如实列为待手动体验。
- 代码路径：`VolumeKeyGate`（单测覆盖）+ `VolumeKeyAccessibilityService`（`MainActivity.isUiVisible` 时隐藏面板并 `return false` 由系统原生调音量；否则 gate 决策）+ `VolumeKeyOverlayController`（单列/双列+即时状态）。
- MuMu final12 只做安装冷启动 smoke；未重新注入硬件事件跑 final12 面板（final7/final8 的 MuMu 面板交互仅作为早期同结构 UI 证据，不等于 final12 单列布局的真机视觉验收）。

## 3. 移除“记住偏好/本地 pin”

- 数据/模型：`AppPrefs` 不再读写 pin；升级时若发现旧 `pin_type_v1/pin_address_v1/pin_name_v1`，删除并写一次性 `legacy_pin_cleanup_pending_v1`，由引擎就绪后调用 `removePreferredDevicesForStrategy` 清除系统旧偏好后删除标记。音量/最近应用/常驻配置保留。
- `RouteTarget` 仅内存身份匹配；`AudioUiState/OutputDevice` 无 pinned/isPinned/pinApplied/pinnedUnavailable；`AudioPrivilegeClient` 无 `pinnedOutput/setPinnedOutput/tryReapplyPinned/preferredMatches` 持久逻辑。
- UI 主界面、快捷面板、通知、诊断和 strings：不再出现“首选/已选（待确认）/跟随系统/首选已记录”等语义；“系统默认”是动作按钮不是选中项；只高亮实际生效设备。
- MuMu final7 截图 `panel-20-final7-nopin.png`：面板仅“系统默认 / 本机扬声器 / 打开声控台”，无 pin 文案；读取 `/data/data/com.yxn.audiodeck/shared_prefs/audiodeck_v1.xml` 无 pin 键写入。
- 系统 AudioPolicy 的会话偏好仍由 AudioManager 接口管理；应用不保存、不重放，并在目标移除/引擎发现失效目标/“系统默认”时清除。进程被系统杀死期间系统策略残留属于 Android 无一次性路由 API 的限制，文档与界面已如实说明“不保存/不自动重放”，未承诺系统永不记住当前路由。

## 4. 待用户手动验收/已知限制

1. final12 实体音量键：在桌面/其他应用单击应弹出单列快捷面板（多设备时）；面板打开后任意时刻再按立即关闭并原生调音量；3 秒内继续按正常加减，停 3 秒后单按重开；打开声控台 App 时音量键直接调音量。
2. 快捷面板单列布局真机视觉（动作数 >3 或长名称）未能在无 root 真机自动注入音量键截图；已由代码与编译覆盖，主界面去重/反馈已真机截图。
3. 真实锁屏/熄屏/通话、磁贴真实展开、长时间后台/耗电、Shizuku 服务被杀重连等未在本轮重复全量真机回归；本轮改动不涉及这些既有路径（只新增前台标志判断与按压缩短等待）。
4. 双蓝牙 fallback 枚举依赖 Android 17 隐藏 A2DP 接口；其他 Android/ROM 不保证，失败自动只显示 AudioManager 可见输出，不影响扬声器/听筒/系统默认。

## 5. 现场恢复

- 测试期间曾把 active A2DP 切到 Clip2；最终通过 final12 界面切回 **OPPO Enco X4**，`mActiveDevice=…4C:82`，并确认主界面“当前实际输出：OPPO Enco X4 / 当前”。
- 未改通话/HFP active、蓝牙配对、其他应用设置；测试仅使用媒体 A2DP 切换。
- 临时 `bt-probe` 研究目录已删除；交付目录仅保留源码、构建日志、APK 与 `test-shots/` 关键截图。

## 6. 迁移到 E 盘后的验证（2026-12-25）

- 迁移：`C:\Users\yxn\Documents\deepseek-harness\default-workspace\AudioDeck` → **`E:\AudioDeck`**；Robocopy exit=1（成功），迁移前/后文件数均为 **1,428**、总字节均为 **115,576,226**；包含 `.git`、Gradle 缓存/构建产物、本地 `test-shots/`、日志与文档。迁移过程中未改动源码。
- 新位置工具链：使用项目自带 `.\gradlew.bat`（Gradle 9.9.4，华为云镜像下载成功）与 `JAVA_HOME=E:\as\jbr`；Android SDK 仍为 `E:\Android\Sdk`。旧 `C:\Users\yxn\.gradle\local-dist\gradle-9.9.4\bin\gradle.bat` 硬编码已从 README 移除，文档改用可移植 Wrapper 命令。
- 迁移后完整构建日志 `E:\AudioDeck\build-migration-e.log`：`:app:testDebugUnitTest :app:assembleDebug :app:lintRelease :app:assembleRelease` → **`BUILD SUCCESSFUL in 1m 6s`**，退出码 0；其中 compile/test/assemble/lint/release 均实际执行（非复用旧路径产物）。
- 测试：`CoreLogicTest` **4** + `VolumeKeyGateTest` **24** = **28 tests / 0 failures / 0 errors**；lintRelease **0 errors / 52 warnings**。
- 新位置复建 release：**211,366 bytes**，SHA-256 `1268A5EE7CB55557C2CA1D6FB766937A01F6A3E3168ED1EB7E76772F46E4280B`；`apksigner` v2 验证通过，签名 DN 不变（`CN=AudioDeck,…`），外部签名密钥仍正常加载。旧 final12 原始交付包（GitHub `v1.0.0` 资产）为 211,298 bytes / `5B491B9F…34F8A0`；同源码、同签名、同版本重新构建，因构建路径/环境变化导致最终二进制哈希不同，两者均通过测试与签名校验。
- 文档：新增 `docs/ARCHITECTURE.md`、`docs/DEVELOPMENT.md`、`CHANGELOG.md`；README 更新当前路径 `E:\AudioDeck`、文档索引、工程结构与 Wrapper 构建说明。公开仓库不包含 `test-shots/`、构建日志、本地 SDK 路径、签名密钥或第三方安装包。
