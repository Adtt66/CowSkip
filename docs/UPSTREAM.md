# 上游代码来源与修改说明

牛跳跳不是 GKD 官方应用，与 GKD 项目无隶属关系。本项目在规则执行层直接内联了 GKD 的源码，
并按 GPL-3.0 的要求在此说明来源、范围与修改。

## 一、上游项目

| 项 | 值 |
|---|---|
| 项目 | GKD |
| 仓库 | https://github.com/gkd-kit/gkd |
| 版本 | v1.13.2 |
| 提交 | `301e7e0a2aeb6ede954dcb93dbf53e56ae45a57d` |
| 提交日期 | 2026-11-13 |
| 许可证 | GPL-3.0-only |
| 官网 | https://gkd.li/ |

获取与本项目内联版本对应的上游原始代码：

```bash
git clone https://github.com/gkd-kit/gkd.git
cd gkd
git checkout 301e7e0a2aeb6ede954dcb93dbf53e56ae45a57d
```

## 二、内联范围

内联代码全部位于 `app/src/main/java/li/gkd/`，共 121 个 Kotlin 文件，**保留上游原始包名 `li.gkd`**
以便与项目自有代码（`com.sheepskip.app`）区分，也便于日后与上游逐文件比对。

| 本项目路径 | 对应上游模块 | 职责 |
|---|---|---|
| `li/gkd/selector/`（含 `engine/`、`property/`、`relation/`、`syntax/`） | `gkd-selector` | 高级选择器的解析、类型检查与匹配引擎 |
| `li/gkd/app/matching/` | `gkd-app` 的 `matching` | 规则匹配主流程、节点查询、动作执行 |
| `li/gkd/app/matching/action/` | `gkd-app` 的 `matching/action` | 点击、手势、返回等动作实现 |
| `li/gkd/app/matching/diagnostics/` | `gkd-app` 的 `matching/diagnostics` | 匹配阶段诊断（本项目有大幅扩充，见下） |
| `li/gkd/app/rule/` | `gkd-app` 的 `rule` | 规则数据模型、分组与字段语义 |
| `li/gkd/app/subscription/` | `gkd-app` 的 `subscription` | 订阅解析、字段校验、位置计算 |
| `li/gkd/app/model/`、`app/data/`、`app/util/`、`app/settings/`、`app/priv/`、`db/` | `gkd-app` 对应目录 | 数据模型、工具函数、权限与数据库适配 |

`app/src/main/java/li/gkd/` 之外的所有代码均为本项目自行编写。

## 三、本项目对上游代码的修改

按性质分为四类，均为适配宿主所需，未改变规则的匹配语义：

**1. 宿主服务替换**

上游动作执行直接依赖 GKD 自身的无障碍服务类（`li.gkd.app.service.A11yService`）。本项目将相关引用
改为牛跳跳的宿主服务 `com.sheepskip.app.SkipService`，并新增 `LiveAccessibilityNodeAdapter`
把 Android `AccessibilityNodeInfo` 适配到上游的 `NodeAdapter` 接口。

**2. 动作保护注入**

新增 `com.sheepskip.app.engine.GkdActionGuard`，在动作提交前插入支付页、验证码页、未知金融页
与误触风险的判定。上游的点击入口（`ActionPerformer` 等）在提交动作前调用该守卫，
被判定为风险时放弃本次动作。这是本项目相对上游最主要的行为差异。

**3. 诊断能力扩充**

`li/gkd/app/matching/diagnostics/` 由上游的 3 个文件扩充到 21 个，增加匹配阶段记录、
节点查询轨迹与失败原因输出，供应用内的运行日志与规则调试页面消费。这些代码只读不写，
不影响匹配与动作结果。

**4. 调度与生命周期接入**

规则运行态、配额与冷却状态由 `com.sheepskip.app.engine` 下的 `NativeRuleRuntime`、
`NativeRuleSchedule`、`GkdExecutionHost` 等类驱动，替换上游基于自身 Application 与
前台服务的调度外壳。字段语义（`actionMaximum`、`matchTime`、`resetMatch`、共享 Key 等）
沿用上游定义，未自造同义时间闸。

## 四、未内联的上游部分

以下上游能力本项目未使用，因此不在仓库中：

- GKD 的 Compose 界面层（`gkd-app` 的 UI 包）——牛跳跳有自己的界面
- 快照审查（inspect）相关代码
- 上游的多模块 Gradle 构建与 KMP 配置——本项目将所需源码收拢进单一 `app` 模块

## 五、第三方组件

| 组件 | 版本 | 许可证 | 上游 |
|---|---|---|---|
| Shizuku API / Provider | 13.1.5 | MIT | https://github.com/RikkaApps/Shizuku-API |
| kotlin-json5 | 0.8.0 | Apache-2.0 | https://github.com/lisonge/kotlin-json5 |
| kotlinx.serialization | 1.12.0 | Apache-2.0 | https://github.com/Kotlin/kotlinx.serialization |
| BouncyCastle | 见构建脚本 | MIT 风格 | https://www.bouncycastle.org/ |
| LibADB | 见构建脚本 | Apache-2.0 | https://github.com/MuntashirAkon/libadb-android |
| SPAKE2 | 见构建脚本 | LGPL-3.0 | https://github.com/MuntashirAkon/libadb-android |

许可证全文随应用打包在 `app/src/main/assets/open_source/`，也可在应用内「设置 → 声明 → 开源声明」离线阅读。

## 六、规则数据

内置规则库来自社区续更项目 [Lin-arm/GKD_subscription](https://github.com/Lin-arm/GKD_subscription)，
以 GKD 原生规则格式（`app/src/main/assets/gkd.json5`）随应用分发。

规则数据是数据而非代码，不因随应用打包而自动适用本项目的 GPL-3.0 许可。二次分发这些规则前，
请自行核对该订阅项目的传播条款。

## 七、许可证

本项目整体（含内联的 GKD 代码及本项目对其所做的修改）以 **GPL-3.0-only** 发布，
全文见仓库根目录 [LICENSE](../LICENSE)。

内联的上游代码版权归 GKD 作者及贡献者所有；本项目自有代码版权归牛跳跳作者所有。
