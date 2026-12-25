# 开发、构建与验证指南

## 1. 当前工作区与环境

- **当前工程位置**：`E:\AudioDeck`（2026-12-25 从旧 C 盘工作区整体迁移，保留全部 Git 历史、构建产物、日志与本地验收截图）。
- **Git 远端**：`git@github.com:caroya1/audiodeck.git`，默认分支 `main`，公开仓库 https://github.com/caroya1/audiodeck 。
- **语言/构建**：纯 Kotlin，无 Compose，无第三方 UI 框架；Android Gradle Plugin 9.5.3（内置 Kotlin）、Gradle 9.9.4、compileSdk 37、buildTools 36.0.0、minSdk 32、targetSdk 35、Java 17 字节码。
- **本机工具链**：JBR 在 `E:\as\jbr`；Android SDK 在 `E:\Android\Sdk`（`local.properties:sdk.dir=E:/Android/Sdk`，该文件被 Git 忽略）。
- **Gradle Wrapper**：项目自带 `gradlew.bat` / `gradlew` 与 `gradle/wrapper/`；本机已通过华为云镜像下载并验证 Gradle 9.9.4。离线环境也可以使用已安装的 Gradle 9.9.4 可执行文件。

```powershell
Set-Location E:\AudioDeck
$env:JAVA_HOME = 'E:\as\jbr'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat --version --no-daemon
```

> 如果 Shell 的 `JAVA_HOME` / Gradle 缓存位置不同，只需指向本机 JDK 25 与 Android SDK 37；源码不依赖 `C:\Users\yxn` 下的路径。发布签名是唯一需在项目外单独配置的密钥材料。

## 2. 常用构建命令

在 `E:\AudioDeck` 根目录 PowerShell 中：

```powershell
# 单测 + debug APK（无需发布密钥）
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --no-daemon --console=plain

# 完整交付检查（需要发布签名配置）
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintRelease :app:assembleRelease --no-daemon --console=plain

# 仅单元测试 / 清理后重建
.\gradlew.bat :app:testDebugUnitTest --rerun-tasks --no-daemon
.\gradlew.bat clean :app:assembleDebug --no-daemon
```

输出位置：

- Debug：`app\build\outputs\apk\debug\app-debug.apk`
- Release：`app\build\outputs\apk\release\app-release.apk`
- 单测 XML：`app\build\test-results\testDebugUnitTest\`
- Lint：`app\build\reports\lint-results-release.txt`

final12 基线（2026-12-20，见 [../VERIFICATION.md](../VERIFICATION.md)）：`BUILD SUCCESSFUL`；28 tests / 0 failures；lint 0 errors / 52 warnings；原始交付 release 211,298 bytes；SHA-256 `5B491B9FEEC8227F5C652B2C5043EA03F1561DE06C718FD2B35698F55D34F8A0`。迁移到 `E:\AudioDeck` 后（2026-12-25）用项目自带 Wrapper 复验：`BUILD SUCCESSFUL in 1m 6s`，28 tests / 0 failures，lint 0 errors / 52 warnings，v2 签名通过；新路径复建产物 211,366 bytes / SHA-256 `1268A5EE7CB55557C2CA1D6FB766937A01F6A3E3168ED1EB7E76772F46E4280B`。详见 VERIFICATION 第 6 节。

## 3. 发布签名

`app/build.gradle.kts` 在 release 任务启动前强制校验签名配置，缺失时直接失败，绝不回退到 debug 签名。

配置加载顺序：

1. 环境变量 `AUDIODECK_KEYSTORE_PROPERTIES` 指向的 `keystore.properties`；
2. 默认 `~/.android/audiodeck-release/keystore.properties`。

`keystore.properties` 需要包含：

```properties
storeFile=相对或绝对 JKS 路径
storePassword=******
keyAlias=audiodeck
keyPassword=******
```

注意：

- **不要把 `.jks`、`keystore.properties`、密码或 `*.keystore` 放进仓库**；`.gitignore` 已覆盖。
- 同签名 release 才能 `adb install -r` 保留 Shizuku 授权/无障碍设置；debug 与 release 签名不同，换装需卸载。
- 验签：

```powershell
& 'E:\Android\Sdk\build-tools\36.0.0\apksigner.bat' verify --verbose --print-certs `
  app\build\outputs\apk\release\app-release.apk
Get-FileHash app\build\outputs\apk\release\app-release.apk -Algorithm SHA256
```

## 4. 运行环境与权限

- 设备：Android 12+（API 32+），推荐 Android 17 真机验证多蓝牙；`adb` 在 SDK platform-tools 或 PATH 中。
- 安装：`adb -s <serial> install -r app\build\outputs\apk\release\app-release.apk`
- 首次启动：启动 Shizuku（root/无线调试/ADB 任一方式），在 App 中授予 Shizuku 权限；按系统引导允许通知、后台常驻，需要快捷面板时开启无障碍服务。
- HyperOS：可在应用信息中允许受限设置、后台弹出界面/悬浮窗、自启动，省电策略设为无限制（详见主界面无障碍说明）。
- 可选检测：

```powershell
adb devices -l
adb shell dumpsys audio | Select-String -Pattern 'Connected devices:|Preferred devices'
adb shell dumpsys bluetooth_manager | Select-String -Pattern 'mActiveDevice:|A2dpStateMachine|STATE_CONNECTED'
adb logcat -d -t 500 | Select-String -Pattern 'AudioDeck|AudioDeckBtRoute|FATAL EXCEPTION'
```

> 发布/排障时请对设备序列号、完整 MAC、截图中的第三方界面脱敏，不要写入提交。

## 5. 测试与改动检查

### 5.1 自动测试

- `CoreLogicTest`（4）：音量曲线、输出类型分类与设备匹配、播放器白名单、音量键 gate 主流程。
- `VolumeKeyGateTest`（24）：final12 新按键语义的边界——面板打开期间任意时刻第二下都原生调节；连续原生 3 秒冷却；长按 repeat；`onOverlayHidden`/`forceHide`；`allowed=false` 锁屏/通话等直通；非音量键忽略。
- 修改 `VolumeKeyGate`/`OutputDevices`/`PlaybackFilter`/`VolumeCurve` 等纯逻辑必须同步补 JVM 单测；`./gradlew.bat :app:testDebugUnitTest --rerun-tasks`。
- 修改 Android UI/反射/服务路径至少运行 `:app:assembleDebug :app:lintRelease`，并尽量在 MuMu/真机做下节验收。

### 5.2 手动验收矩阵（每次发版建议）

| 范围 | 关键步骤 | 期望 |
|---|---|---|
| 音频输出 | 打开主界面，连两副蓝牙 | 列表去重；系统默认/扬声器/听筒/两副耳机各一行；当前行仅实际输出高亮 |
| A2DP fallback | X4 active 时点击 Clip2，再点 X4 | 目标实际 `mActiveDevice` 改变；即时“切换中/已切换到”；AudioManager 最终列出目标；失败能回退报错 |
| 无记忆 | 切换输出后杀进程/重启，读取 `audiodeck_v1.xml` | 无 `pin_*` 写入；无“首选/已选/跟随系统”文案；旧安装升级时旧键被清理 |
| 快捷面板 | 桌面亮屏解锁 → 单按音量键 | 面板出现，音量不变；点卡片外/Back 只关面板；8s 无操作自动隐藏，卡片内点击续期 |
| 面板内调音量 | 面板可见时立刻或等待数秒后按音量键 | 任意时刻均关闭面板并显示原生音量 UI 调一步；之后 3 秒内连按继续原生；停 3 秒后单按重开 |
| App 前台 | 打开声控台界面按音量键 | 直接调系统音量，不弹快捷面板 |
| 安全直通 | 锁屏/熄屏/通话/通信模式按音量键 | 不消费、不显示面板，系统原生调节 |
| 每应用音量 | 真实播放器播放时调百分比/静音/重置 | 播放器实际增益变化，100% 恢复；配置退出重进保留 |
| 后台/磁贴 | 开常驻、切后台/熄屏、点磁贴 | 新播放器自动套用；服务和通知状态正确 |
| 隐私 | 检查 Manifest/仓库差异 | 无网络权限、无 keystore/密码/截图/序列号/真实 MAC 提交 |

### 5.3 真机/模拟器限制

- 无 root 真机只能用触摸/硬件物理按键测试快捷面板，`adb shell input keyevent` 不经过无障碍硬件键分发路径，不能作为面板拦截证据；MuMu root 环境用 `sendevent` 注入 `/dev/input/event*` 才走硬件路径。
- MuMu Android 12 无真实双 A2DP，也通常无 BLE/真实锁屏；多耳机与真实路由切换以 Android 17 真机为准。
- A2DP 切换由系统栈完成，真机实测约 0.7–1.1 秒；应用层测试应验证乐观反馈、实际确认和回退，不应断言亚 100ms 出声。

## 6. 代码约定与改动清单

- `core/` 保持纯 Kotlin/JVM 可测，不引入 Android 依赖；时间阈值作为构造参数便于单测。
- 不在 UI 代码直接调用 Shizuku/Binder；所有特权操作经 `AudioPrivilegeClient` 的引擎线程并返回/发布 `AudioUiState`。
- 新增反射调用必须可降级：捕获 `Throwable`、在诊断中暴露能力标志、不阻塞主线程、不改动其它可用功能。
- 线程：`AudioPrivilegeClient` 内有唯一 worker；主线程更新 View。不要在主线程做 Shizuku 事务、轮询或等待。
- 用户可见文案用中文并保持实际：路由结果只在真实生效或系统接受后乐观显示并随后核对；“系统默认”不是选中项。
- 涉及 UI 操作/路由时，保持 pending 状态与 Toast 取消逻辑，避免连续点击排队和不反馈。
- 更新功能/权限/行为时同步更新 `README.md`、本目录文档、`VERIFICATION.md` 与必要测试；版本发布更新 `CHANGELOG.md` 和 GitHub Release。

## 7. 常见问题排查

| 现象 | 检查/处理 |
|---|---|
| 诊断“媒体路由接口：不可用” | Shizuku 是否运行并授权、UID 是否为预期特权身份；查看 `最近错误`；Android 17/HyperOS 真机已验证，其它 ROM 可能接口不同 |
| 诊断“蓝牙多设备切换：不可用” | 设备是否 Android 17/有蓝牙硬件；Shizuku 是否允许 shell 身份；查看 `adb logcat -s AudioDeckBtRoute`；失败属可选能力降级 |
| 只显示 active 蓝牙耳机 | 确认两台在系统蓝牙中均连接（A2DP connected）；检查 bridge 日志/蓝牙是否关闭；重连 Shizuku 后再看诊断 |
| 点击切换后提示失败/回退 | 查看 `dumpsys bluetooth_manager` 的 `mActiveDevice` 与 `dumpsys audio` 的 Connected devices 是否最终变化；可能是 ROM 拒绝接口/另一音频策略占位 |
| 快捷面板不弹 | 是否在声控台 App 前台（此时按设计直通）；是否锁屏/熄屏/通话；无障碍是否开启且服务连接；通知/悬浮窗权限；诊断“快捷面板状态”最后失败 |
| 面板恢复了旧版多行截断 | 确认安装的是 final12；该版按动作数量/标签长度切单列；清理旧安装缓存或核对 APK SHA-256 |
| `gradlew.bat` 下载失败 | 检查 `gradle/wrapper/gradle-wrapper.properties` 华为镜像可达性；离线使用本机 Gradle 9.9.4 可执行文件，或下载到 `GRADLE_USER_HOME` |
| release 任务报“发布签名未配置” | 配置 `AUDIODECK_KEYSTORE_PROPERTIES` 指向外部 `keystore.properties` 及 JKS；不要为了构建把密钥放进仓库 |
| 旧安装有旧偏好 | final12 启动会删除旧 `pin_*` 并清理系统策略；若进程在清理前被杀，重新启动触发；查看 `audiodeck_v1.xml` 与诊断最近错误 |

## 8. 发布与仓库维护

```powershell
# 提交前检查
git status --short --branch
git diff --check
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintRelease --no-daemon

# 推送 main（SSH key 已在开发机配置）
git push origin main
```

发布新版本时：

1. 更新 `app/build.gradle.kts` 的 `versionName/versionCode`（按语义化版本）。
2. 更新 `CHANGELOG.md`、`README.md` 与 `VERIFICATION.md` 的构建/哈希/测试数据。
3. 打 `vX.Y.Z` tag 并创建 GitHub Release（附带 release APK 与 SHA-256）。
4. 不提交 `build-*.log`、`test-shots/`、`local.properties`、`shizuku.apk`、`*.jks`、`keystore.properties`；这些已在 `.gitignore` 中排除。
