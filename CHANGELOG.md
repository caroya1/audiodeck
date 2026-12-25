# 更新日志

本项目遵循语义化版本（`MAJOR.MINOR.PATCH`）。

## [Unreleased]

### 文档与仓库

- 项目工作区迁移到 `E:\AudioDeck`，保留完整 Git 历史与本地验证资料。
- 新增 `docs/ARCHITECTURE.md`、`docs/DEVELOPMENT.md`、`CHANGELOG.md`；README 补充目录结构、文档索引与可移植的 Wrapper 构建命令。
- 公开仓库移除原始设备截图（含第三方 App/个人信息），保留源码、测试、构建脚本与脱敏验证记录。
- 迁移后在 `E:\AudioDeck` 用自带 Gradle Wrapper 全量复验通过（28 tests、lint 0 errors、release v2 签名）；复建 APK 211,366 bytes / SHA-256 `1268A5EE…280B`（原 `v1.0.0` Release 资产仍为 211,298 bytes / `5B491B9F…F8A0`）。

## [1.0.0] - 2026-12-20

首个公开版本（final12）。

### 新增与改进

- 居中快捷面板：解锁亮屏非通话时单按音量键呼出，不改变音量；8 秒空闲隐藏、卡片内交互续期、点卡片外只关闭且不穿透、Back 只关面板、窗口失败冷却重试。
- 多输出/长名称自动单列全宽布局，避免蓝牙耳机名称被截断、中文按钮换行拆字。
- 每应用独立音量、静音/恢复、100% 重置、后台常驻通知、快速设置磁贴与开机恢复。
- Android 17 真机双蓝牙 A2DP：同时列出 active 与 fallback 耳机（OPPO Enco X4 / Clip2），通过 Shizuku 包装的 A2DP profile 直接切换 active device；按地址末 4 位去重 AudioManager 与蓝牙接口的重复条目。
- 切换即时反馈：点击立即显示“切换中…”；蓝牙层接受后乐观更新当前输出并提示“已切换到 …”，后台核对实际 AudioManager 路由并在失败时回退/报错；Toast 先取消旧提示不排队。
- 音量键规则放宽：面板打开期间任意时刻再按音量键都直接进入原生媒体音量调节；连续调节冷却 3 秒；长按连发同样原生；声控台 App 前台时音量键全部直接交给系统；锁屏/熄屏/通话严格直通。

### 移除

- 彻底移除本地“记住输出/首选设备/pin”保存、自动重放与相关 UI/通知/诊断文案；旧版本 `pin_*` 键在升级时删除并一次性清理旧系统 AudioPolicy 偏好。
- 移除按固定 350ms 双击窗口判断的旧逻辑，以及“系统已接受但实际路由未切换”时仍宣称成功的旧反馈路径。

### 验证基线

- `:app:testDebugUnitTest :app:assembleDebug :app:lintRelease :app:assembleRelease` 通过；28 tests（`CoreLogicTest` 4 + `VolumeKeyGateTest` 24），lint 0 errors / 52 warnings。
- Release APK：211,298 bytes；SHA-256 `5B491B9FEEC8227F5C652B2C5043EA03F1561DE06C718FD2B35698F55D34F8A0`；MIT 许可。
- 真机 A2DP active 切换实测约 0.7–1.1 秒；详细证据与待手动验收项见 `VERIFICATION.md`。
