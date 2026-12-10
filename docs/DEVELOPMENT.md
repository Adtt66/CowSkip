# 开发记录

本文件记录牛跳跳 2.0 从 1.5 独立开线时的工具链升级与 UI 改版细节。内容偏实现取舍，
面向要改这个项目的开发者；产品介绍与构建方式见 [README](../README.md)。


## 一、工具链整体上台阶

| 项 | 1.5 | 2.0 | 说明 |
|---|---|---|---|
| AGP | 8.7.3 | **9.4.1** | AGP 9 内置 Kotlin 支持，去掉了 `org.jetbrains.kotlin.android` 插件 |
| Kotlin | 2.0.21 | **2.4.21** | Compose 编译器插件必须与 Kotlin 主版本严格同版本 |
| Compose 编译器插件 | 2.0.21 | **2.4.21** | |
| Compose BOM | 2024.12.01 | **2026.09.00** | 一次带动 Compose 1.12.1 + Material3 1.4.0 |
| androidx core | 1.15.0 | **1.19.1** | |
| androidx activity-compose | 1.9.3 | **1.13.0** | |
| androidx lifecycle | 2.8.7 | **2.11.0** | |
| compileSdk | 35 | **37** | AGP 9.4.1 要求 ≥36；最新 androidx 要求 ≥37 |
| targetSdk | 35 | 35（不变） | targetSdk 改会引入新的受限行为，无障碍服务还没适配 |
| Gradle | 8.9（无 wrapper） | **9.9.1 + wrapper** | AGP 9.4.1 硬性要求 Gradle ≥ 9.6 |
| 毛玻璃 | — | **Haze 2.1.0** | `haze` + `haze-blur` + `haze-glass` 三个构件缺一不可 |

**踩过的坑（都已在代码注释里写明原因）：**

1. **AGP 9 不再需要 `org.jetbrains.kotlin.android`**。保留它直接构建失败：
   `The 'org.jetbrains.kotlin.android' plugin is no longer required for Kotlin support since AGP 9.0`。
   高版本 KGP（2.4.21）要按官方文档写在顶层 `buildscript.dependencies` 里，
   写在 `plugins {}` 块里的 version 会被 AGP 忽略。
2. **AGP 9 删掉了 `android.kotlinOptions`**。`jvmTarget` 改到 Kotlin 插件自己的
   `kotlin { compilerOptions { ... } }` 里。
3. **compose `shared-element` 构件已并入 `animation`**。单独声明会报
   `Could not find androidx.compose.animation:shared-element`（无版本号）。
4. **Haze 2.x 的构件名不是 `haze-material3`**。正确的是 `haze` / `haze-blur` / `haze-glass`；
   少加 `haze-blur` 会找不到 `Modifier.hazeBlur` 扩展。

## 二、UI 改版

### 毛玻璃

- 新增 `ui/Glass.kt`：渐变背景层（`LSGradientBackdrop`）+ 玻璃卡片（`LSGlassCard`）+ 玻璃药丸。
- 背景层是**毛玻璃的前提**：2.0 铺了一层渐变 + 两团柔光斑，模糊之后边缘会散开，才有玻璃感。
- 用 Haze 的 `hazeBlur`（纯模糊）而不是 `hazeGlass`（带折射）。
- `ui/Components.kt` 的 `LSCard` 从实色卡片升级为玻璃卡片，**自动降级**：
  拿不到 HazeState 时退回半透明实色，不崩不黑屏。

### 悬浮岛

- 新增 `ui/FloatingIsland.kt`：灵动岛式交互 —— 平时是顶部一个小胶囊，
  点开就**就地长大**成信息面板，不是弹对话框、不是跳页面。
- 尺寸用**弹簧**而非 tween：tween 被连续点击打断时会硬跳，弹簧会带着当前速度续上。
- 内容用 alpha 单独做淡入淡出，不叠 expandVertically 自带的 fade（淡两次会糊成一团）。
- 已接入首页：折叠态显示状态 + 今日已跳次数，展开显示今日/累计/规则三项统计。

### 流体动效

- 新增 `ui/theme/Motion.kt`：统一管理曲线与弹簧参数。
- 底部导航改成毛玻璃胶囊，选中底座用**低阻尼弹簧**做弹性缩放 + 图标缩放，
  选中文字用 alpha 淡入（始终占位，切换时布局不跳）。
- 详情页转场从「整页横向滑动」升级为**共享元素转场**：
  应用图标从列表行「飞」到详情页头部，用户视线不用重新定位。
  用 `SharedTransitionLayout`（Compose 1.7+ 实验性 API，已显式 OptIn）。
- 共享元素两侧必须用**同一个 key**（包名），否则 Compose 视为两个无关元素，不产生联动。

## 三、界面规范

新增页面必须先读 `ui/Components.kt`、`ui/theme/LsSpace.kt` 和一个同层级现有页面。

- 一级页复用 `PageHeader`
- 二级页以 `SplashLabelsPage` 为对照，复用 `SubpageHeader` / `SubpageIntro`，
  接现有右进右出返回与浮岛隐藏
- 间距用 `LsSpace`，卡片用 `LSCard`，入口用 `SettingRow`
- 确认框用 `LsAlertDialog` 的靠下宽卡、居中标题与等宽双胶囊；
  不得另起全屏 Dialog 代替二级页，也不得用默认 M3 AlertDialog 代替公共弹窗
- 明暗主题截图检查通过后才能称 UI 完成

## 四、引擎约束

以下为长期有效的实现约束，改动引擎前先读：

- **事件驱动、静止零扫描**：息屏时 `eventTypes=0`，无心跳、无 WakeLock、无常驻 root 守护。
  无障碍的三个抓树入口统一走 `engine.post`，主线程只拷包名与类名。
- **不自造语义**：GKD 字段按原生语义处理。`actionMaximum` 未声明视为不限、`0` 表示禁止；
  组级值为各规则默认值；规则间共享靠 Key。不自造同义时间闸。
- **成功不统一置 `splashDone`**：后继动作按配额、冷却与时限各自判定。
- **不做后验补点**：节点 `true` 或手势 `completed` 即按 GKD 提交，`cancel` / `reject` 不记。
  手势是纯 `moveTo` 单点，禁止 `lineTo`。
- **动作前保护保留**：支付页、验证码、未知金融页的判定在动作提交前执行，不因追求跳过率移除。
- **亮屏重置**：亮屏时按 GKD 的 `ScreenOn` 调用 `resetState`；支付/静默恢复不冒充亮屏，
  重复亮屏通知去重。

## 五、版本号规则

- `versionName = 2.3.YYMMDD.月内流水`，流水号在同月递增、换月重置
- `versionCode = yyyymmddNN`，独立日序，必须大于已交付版本

否则系统按同版本重装，无障碍服务不重建，用户会看到「装了新版但行为没变」。

## 六、ColorOS 适配注意

- 覆盖安装后分别核对系统授权名单与实际绑定；安装期间可能短暂解绑，不能仅凭该瞬间认定授权被关闭。
- 当前只注册主无障碍组件 `com.google.android.accessibility.selecttospeak.SelectToSpeakService`，
  `SkipService` 为实现基类；不再注册或补回独立小程序服务。
- 节点树可见性需按实际页面验证，不能以「至少启用两个第三方服务」作为保证。
- 权限页变 AOSP 原生样式的真因是 开启禁用系统优化，停止禁用后恢复。
