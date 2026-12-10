# 发布流程

> 注意：本文档是上游 2.3 时期的发布流程，本分支当前版本是 3.1.261210.01，
> 下面的版本号示例（2.3.261210.92）和更新通道已过期，仅供参考。

面向维护者。一次完整发布包含：定版本 → 构建验证 → 提交打 tag → 创建 Release → 同步自有更新通道。

## 一、发布前检查

- [ ] `app/build.gradle.kts` 的 `versionCode` 大于上一个已发布版本（否则系统按同版本重装，无障碍服务不重建）
- [ ] `versionName` 与 `versionCode` 的日期段一致
- [ ] 单元测试通过：`./gradlew :app:testDebugUnitTest`
- [ ] Release 构建通过：`./gradlew :app:assembleRelease`
- [ ] lint 无新增致命项：`./gradlew :app:lintVitalRelease`
- [ ] 真机覆盖安装后核对版本号、无障碍绑定与本地数据是否保留
- [ ] 工作区无未提交改动（`git status` 干净）

## 二、版本号

| 字段 | 规则 | 示例 |
|---|---|---|
| `versionName` | `2.3.YYMMDD.月内流水`，流水号同月递增、换月重置 | `2.3.261210.92` |
| `versionCode` | `yyyymmddNN`，独立日序，必须大于已交付版本 | `2026121003` |

## 三、签名

签名材料**不随仓库分发**，只保存在维护者本地。
`app/build.gradle.kts` 从 Gradle 属性读取密码，属性缺失时自动跳过签名配置，
贡献者仍可正常构建（用默认调试密钥）。

签名体系于 2026-12-10 完成迁移：换用独立的 `sheepskip-v2.jks`（RSA 4096），
并通过 APK Signature Scheme v3.1 的轮换链让历史用户免卸载升级。

本机配置（写入 `~/.gradle/gradle.properties`，在仓库之外）：

```properties
SHEEPSKIP_STORE_PASSWORD=***
SHEEPSKIP_KEY_PASSWORD=***
```

首次在新机器上发布时，把签名材料从备份介质拷回 `keystore/` 目录。三件套缺一不可：

| 文件 | 作用 | 丢失后果 |
|---|---|---|
| `sheepskip-v2.jks` | 当前发布证书（RSA 4096，SHA-256 `b051516a…8f2a`） | 无法签出新版 |
| `sheepskip-release-legacy-debug.jks` | 旧证书，仅用于生成 v3.1 轮换链 | 13+ 设备无法覆盖安装 |
| `lineage.bin` | 旧→新的签名轮换证明 | 同上，且**不可重建** |

**lineage.bin 一经发布不可替换。** 它记录了旧证书到新证书的信任链，丢失或更换意味着
所有历史用户必须卸载重装、本地开关与记录全部丢失。必须离线多份备份。

签名材料永不进仓库（`.gitignore` 已排除 `*.jks`、`*.keystore`、`keystore/lineage.bin`）。

## 三之二、签名轮换（每次发布必做）

Gradle 只签 v2/v3，**不含 lineage**。直接发布 `assembleRelease` 的产物，Android 13+
会报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。发布前必须补签：

```bash
update/sign-lineage.sh \
  app/build/outputs/apk/release/app-release.apk \
  dist/SheepSkip-2.3.261210.92.apk
```

脚本用新证书签 v2/v3，再用 `--next-signer` 加旧证书与 `--lineage` 写入轮换链。
补签后按系统版本分级验证：

- Android 7.0–12：验证块仍是旧证书，可直接覆盖
- Android 13+：新证书 + lineage 证明，同样可直接覆盖

校验签名：

```bash
$ANDROID_HOME/build-tools/35.0.0/apksigner verify --print-certs -v dist/SheepSkip-*.apk \
  | grep -E "Verified using|SHA-256"
```

预期看到 `Verified using v2 scheme: true`、`v3 scheme: true`、`v3.1` 轮换信息。

> **调试包与发布包同证书。** `debug` 构建也指向 `sheepskip-v2.jks`（不带 lineage），
> 因为设备上的包已记录新证书，v3.1 轮换是单向的，回退到旧 debug key 会装不上。

> **换证书必须同步应用内的自校验常量。** `app/src/main/java/com/sheepskip/app/data/SignatureCheck.kt`
> 的 `OFFICIAL_CERT_SHA256` 必须与发布证书一致，否则正式包会把自己的服务拦掉。


## 四、构建发布包

```bash
./gradlew :app:assembleRelease --console=plain
```

产物：`app/build/outputs/apk/release/app-release.apk`（arm64-v8a）。

**这个产物还不能直接发布**——Gradle 没有写入 lineage，必须先跑「三之二」的补签脚本。
补签后再记录体积与哈希：

```bash
ls -l dist/SheepSkip-*.apk
sha256sum dist/SheepSkip-*.apk
```

## 五、提交与打 tag

tag 必须指向**构建该 APK 时所用的那个提交**，否则 GPL 要求的「对应源码」与实际二进制不符。

```bash
git add -A
git commit -m "release: 2.3.261210.92"
git tag -a v2.3.261210.92 -m "牛跳跳 2.3.261210.92"
git push origin main
git push origin v2.3.261210.92
```

## 六、创建 GitHub Release

在仓库 Releases 页面新建，或在命令行用 API：

- **Tag**：`v2.3.261210.92`（与 `versionName` 一致）
- **标题**：`牛跳跳 2.3.261210.92`
- **正文**：用户可见的更新说明，只写实际改动，不写开发过程
- **附件**：`app-release.apk` 重命名为 `SheepSkip-2.3.261210.92.apk` 后上传
- **源码**：GitHub 会为 tag 自动生成 `Source code (zip/tar.gz)`，保留即可

## 七、GPL-3.0 合规检查

发布二进制时必须同时提供完整对应源码，以下任一项即可满足：

- Release 的 tag 指向构建该 APK 的提交（推荐，源码随 tag 永久可获取）
- 或在 Release 附件中额外上传该提交的源码压缩包

每次发布前确认：

- [ ] tag 指向的提交能独立构建出同一 APK（工作区无未提交改动）
- [ ] 仓库根目录 `LICENSE` 存在且为 GPL-3.0 全文
- [ ] `docs/UPSTREAM.md` 中的上游版本与提交号与实际内联代码一致
- [ ] `app/src/main/assets/open_source/` 下第三方许可证全文齐全
- [ ] 应用内「设置 → 声明 → 开源声明」可离线阅读上述文本
- [ ] 若本次升级了 GKD 上游，同步更新 `docs/UPSTREAM.md` 的版本、提交号与修改说明

## 八、同步自有更新通道

应用内置的更新检查指向维护者自建地址（`UpdateChecker.DEFAULT_UPDATE_URL`），
与 GitHub Release 相互独立。若本次需要推送更新提示：

1. 把 APK 上传到更新服务器
2. 更新版本清单 JSON（版本号、下载地址、更新说明）
3. 在应用内手动触发一次检查，确认能读到新版本且不误报

更新清单里的版本号必须与 `versionCode` 一致，否则客户端会判定为「已是最新」。

## 九、回滚

APK 出问题时：

1. 在 Releases 中把问题版本标记为 pre-release 或删除附件
2. 保留 tag 与源码不动（已分发的二进制对应的源码必须继续可获取）
3. 修复后发布更高的 `versionCode`，不要复用旧版本号

已安装用户的降级只能靠卸载重装，因此宁可多测一轮，也不要发出需要回滚的版本。
