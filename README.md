# 声控台（AudioDeck）

纯原生 Kotlin Android 应用（`com.yxn.audiodeck`，versionName `1.0.0`）：切换媒体输出、按应用独立调音量/静音，并可选在按音量键时呼出居中的「快捷面板」。应用不联网，无本地“记住输出/首选/固定设备”功能。

当前本地工作区：**`E:\AudioDeck`**。公开仓库：https://github.com/caroya1/audiodeck ，使用 [MIT License](LICENSE)。

## 项目文档

- [README.md](README.md)：功能、构建安装、权限隐私、已知限制（本文件）
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)：模块分层、Shizuku/蓝牙 A2DP 桥接、路由状态流、音量键状态机、失败降级
- [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)：开发环境、Gradle 命令、签名配置、测试矩阵、排障、发布维护
- [VERIFICATION.md](VERIFICATION.md)：final12 实际构建、单测、lint、真机与 MuMu 验证记录
- [CHANGELOG.md](CHANGELOG.md)：版本变更历史

## 当前行为（final12）

### 媒体输出与多蓝牙耳机

- 媒体输出列表只显示**当前实际/可立即切换的输出**：系统默认、本机扬声器、听筒、已连接的蓝牙耳机及系统提供的其他输出。
- 同一台耳机同时由 AudioManager 和蓝牙接口返回时按 MAC 末 4 位十六进制去重，列表、快捷面板、通知均只显示一行。
- Android 17 真机双耳机场景：`OPPO Enco X4` 为当前 A2DP 时，仍可列出并切换连接到同一个蓝牙栈的 fallback 耳机 `OPPO Enco Clip2`。实现通过 Shizuku（shell 身份）调用蓝牙 A2DP profile 的 `getConnectedDevices / setActiveDevice`；这只切换媒体 A2DP，不改通话/HFP 路由，也不写本地记忆。
- “系统默认”清除手动输出偏好，由系统决定当前路由；应用不在启动、重连或后台自动重放已选设备。手动输出在系统 AudioService 中只作当前会话路由，断开/重启或点“系统默认”可清除；OS 蓝牙栈自身对最近活跃设备的默认行为不由本应用控制。
- 切换反馈：点击后立即标记“切换中…”并弹出提示；蓝牙层接受 `setActiveDevice` 后马上乐观显示目标并提示“已切换到 …”，随后后台核对 AudioManager 实际路由（最长约 5 秒）。新提示会取消旧提示，不排队滞后。若蓝牙层未确认或系统未保持路由，会回退并显示错误。

### 快捷面板

- 解锁亮屏、非通话时，**单按一次**音量加/减键被消费且不加减音量，屏幕正中出现深色大卡片。
- **面板打开期间任意时刻再按音量键**都视为调节音量（不再要求 0.35 秒内双击）：关闭面板，直接执行一次系统媒体音量步进并显示原生音量 UI。
- 之后连续按保持原生调节；静默 **3 秒**内继续按仍正常加减，静默超过约 3 秒后下一次单按重新呼出面板；长按/连发同样进入原生调节。
- **声控台界面本身在前台时，音量键全部直接交给系统调音量，不弹快捷面板。**
- 卡片约 8 秒无操作自动隐藏；卡片内点击/滑动会续期；点卡片外只关闭面板，不穿透到底层控件；Back 只关面板；面板窗口不可用时 3 秒冷却重试并 Toast。
- 面板内容多或名称较长时自动改为**单列全宽按钮**（如真机系统默认+扬声器+听筒+两副耳机+打开声控台），避免“OPPO Enco Clip2”“本机扬声器”被截断/拆字；短列表（MuMu 的系统默认+扬声器+打开声控台）仍为两列。
- 锁屏、熄屏、通话等不允许状态：音量键一律不消费、直接交给系统，并清空面板/原生状态。

### 每应用音量与后台

保留原有能力：每应用独立增益/静音、重置 100%、前台服务与常驻通知、后台/熄屏自动套用；配置持久化只包含每应用音量、最近应用/音量、常驻开关，以及升级时一次性清理旧 `pin_*` 键的迁移标记。**输出选择不落盘。**

## 构建与安装

环境：Windows、Android Studio JBR（本机 `E:\as\jbr`）、Android SDK（本机 `E:\Android\Sdk`，platform 37 / build-tools 36.0.0）、Gradle 9.9.4。项目自带 Gradle Wrapper，可从任意目录/机器构建：

```powershell
Set-Location E:\AudioDeck
$env:JAVA_HOME = 'E:\as\jbr'   # 改为你本机 JDK 根目录
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintRelease :app:assembleRelease --no-daemon
```

没有 release 签名时可以只构建 debug 与单测：`.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --no-daemon`。发布签名配置方式与更多命令见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)。

final12 原始交付包（2026-12-20，已通过真机验证并作为 GitHub `v1.0.0` Release 资产）：

- `app/build/outputs/apk/release/app-release.apk`
- **211,298 bytes**，SHA-256 `5B491B9FEEC8227F5C652B2C5043EA03F1561DE06C718FD2B35698F55D34F8A0`
- `apksigner` v2 验签通过，签名 DN `CN=AudioDeck, OU=Personal, O=AudioDeck, L=Local, ST=Local, C=CN`
- 单测 **28 tests / 0 failures / 0 errors**（`CoreLogicTest` 4 + `VolumeKeyGateTest` 24）
- lintRelease **0 errors / 52 warnings**
- 发布密钥在项目外，仓库不含 JKS/密码。

迁移到 `E:\AudioDeck` 后（2026-12-25）用项目自带 Wrapper 从新路径执行同一完整任务重新构建通过：`:app:testDebugUnitTest :app:assembleDebug :app:lintRelease :app:assembleRelease`，28 tests / 0 failures，lint 0 errors / 52 warnings，v2 验签通过；新产物为 **211,366 bytes**，SHA-256 `1268A5EE7CB55557C2CA1D6FB766937A01F6A3E3168ED1EB7E76772F46E4280B`（同源码同签名，构建路径/环境变化导致二进制字节与旧交付包不同）。

安装/升级（同签名 release 可覆盖保留 Shizuku 授权与无障碍设置）：

```powershell
adb -s <serial> install -r app/build/outputs/apk/release/app-release.apk
```

## 工程结构

```text
AudioDeck/
├── app/src/main/java/com/yxn/audiodeck/   Kotlin 源码（UI / audio / core / data / service）
├── app/src/main/res/                       布局、图标、颜色、无障碍与备份配置
├── app/src/test/java/…/core/               JVM 单元测试（VolumeKeyGate / CoreLogic）
├── toneapp/                                测试辅助 Tone 生成器（非发布主模块）
├── docs/                                   架构与开发文档
├── gradle/wrapper/                         Gradle Wrapper 配置（项目自带）
├── test-shots/                             本地验收截图（含第三方界面/隐私，仅本地，不随公开仓库发布）
├── README.md / VERIFICATION.md / CHANGELOG.md / LICENSE
└── build-*.log                             本地构建日志（Git 忽略）
```

模块职责、线程模型和关键调用链详见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

## 权限与隐私

- 无 INTERNET/网络权限；不读取通知、不读取屏幕内容。
- 无障碍服务只接收音量加/减与 Back 键事件；`MainActivity` 前台标志是本进程内存值。
- Shizuku 特权仅用于 AudioService 路由/音量接口及可选蓝牙 A2DP 切换；无 Bluetooth 设备或旧系统自动降级为“蓝牙多设备切换：不可用”，不影响扬声器/系统默认/AudioManager 可见输出。
- 旧版 `pin_type_v1 / pin_address_v1 / pin_name_v1` 在升级启动时删除，并一次性清除旧系统 AudioPolicy 偏好；新版本不再写入任何输出记忆键。

## 已知限制

- 真机 A2DP 切换耗时由系统蓝牙栈/音频策略重建决定，实测约 **0.7–1.1 秒**（从点击到 `mActiveDevice` 变化）；UI 反馈可即时，但不能把系统重配变为零耗时。AudioManager 实际媒体路由有时比蓝牙 active 再晚数百毫秒到数秒，后台核对最长约 5 秒。
- 多蓝牙 fallback 枚举依赖 Android 17 隐藏 `IBluetooth.getProfileOneway` / `IBluetoothA2dp` 接口与 shell 权限（真机 Shizuku uid 2000 已验证）。其他 ROM/Android 版本不保证；失败自动退回普通 AudioManager 输出列表。
- Media 路由只改媒体；通话/铃声/闹钟不随之切换。蓝牙 HFP 的 active device 可能仍在原耳机。
- 真实物理按键的长按 repeat、真实锁屏/熄屏/通话由系统的运行时行为未在无 root 真机做完整自动回归；由状态机单测与 MuMu 硬件事件注入覆盖。真机无 root 无法注入硬件音量键。

## 证据与截图

验证过程与结果详见 [VERIFICATION.md](VERIFICATION.md)。原始真机/MuMu 截图包含第三方 App 界面、头像和设备信息，只保留在维护者本地验收档案中，不随公开仓库发布。

## 开源许可

本项目以 [MIT License](LICENSE) 开源。第三方依赖（Shizuku API/provider、HiddenApiBypass、JUnit 4 等）归各自作者所有，遵循其各自的发布许可证；本项目不包含这些组件的签名私钥或用户数据。

## 参与贡献

Issue / PR 请描述 Android 版本、ROM、是否 root、Shizuku 版本与复现步骤。不要提交签名密钥、个人截图、设备序列号、真实 MAC 地址或任何令牌。提交前至少运行：

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --no-daemon
```
