牛跳跳 3.1.261210.01 源码说明（基线 SheepSkip 2.3.261210.98）
===========================

一、项目与版本
牛跳跳是一款借助无障碍服务实现模拟点击的自动化工具，帮助用户点击界面上的指定按钮，减少重复操作，节省用户的时间。
牛跳跳不是 GKD 官方应用。
本版本接入并启用了 GKD v1.13.2（提交 301e7e0）的原生规则运行态、调度、
节点查询和动作链，牛跳跳负责配置、记录与 Android 宿主适配。
上游原始代码的版权归其作者及贡献者所有。
GKD 上游：https://github.com/gkd-kit/gkd
内联范围与本项目所做修改：docs/UPSTREAM.md

请核对 APK「设置 → 版本信息」中的版本号与该发布附带的源码版本标识；
项目中的 versionName 和 versionCode 以 app/build.gradle.kts 为准。
GKD 上游仓库不含牛跳跳的修改，不能代替此 APK 版本的完整对应源码。

二、构建
1. 安装 JDK 17 和 Android SDK Platform 37，配置 JAVA_HOME，并使用 Android Studio
   设置 SDK 路径，或在项目根目录的 local.properties 中填写 sdk.dir。
2. 在项目根目录执行 ./gradlew :app:assembleDebug；Windows 可执行
   gradlew.bat :app:assembleDebug。Gradle Wrapper 版本见 gradle/wrapper/。
3. 调试 APK 默认为 app/build/outputs/apk/debug/app-debug.apk。首次构建需要下载依赖。
   调试签名与发布签名不同，通常不能覆盖签名不同的已安装正式版。
   重新发布时须使用独立签名配置，不要公开现网签名密钥或密码。

三、目录
app/src/main/java/         应用、无障碍服务和规则引擎源代码
app/src/main/assets/       随应用打包的规则数据和开源许可文本
app/src/main/res/          应用资源
app/build.gradle.kts       应用构建配置、版本号和依赖声明
build.gradle.kts、settings.gradle.kts、gradle/wrapper/     工程构建配置

四、许可证与对应源码
GKD 上游代码及本项目对该代码的修改适用 GNU General Public License v3.0。
许可证英文全文见 app/src/main/assets/open_source/GPL-3.0.txt，也可以在
「设置 → 声明 → 开源声明」离线阅读。按许可证规定可使用、修改和再分发。
再分发时须保留适用的版权及许可声明，分发二进制时须按 GPL-3.0 的规定提供
完整对应源码。完整对应源码不是单独的许可证、此说明或上游链接；具体范围
以许可证为准，包括本版本修改及生成、安装、运行和修改作品所必需的源代码
与构建脚本。

请从 APK 原发布渠道获取与该版本匹配的完整源码包，缺失时向发布者索取。
发布者应将同版本的完整源码包与 APK 一并提供，并注明匹配的版本号。

本版本使用的相关第三方组件：
- Shizuku API / Provider 13.1.5：MIT，Copyright (c) 2021 RikkaW。
  上游：https://github.com/RikkaApps/Shizuku-API
  正文：app/src/main/assets/open_source/Shizuku-MIT.txt
- kotlin-json5 0.8.0：Apache-2.0，上游：https://github.com/lisonge/kotlin-json5
- kotlinx.serialization JSON 1.12.0：Apache-2.0，
  上游：https://github.com/Kotlin/kotlinx.serialization
  Apache-2.0 正文：app/src/main/assets/open_source/Apache-2.0.txt

五、规则数据与测试说明
内置规则库来自社区续更项目 Lin-arm/GKD_subscription。规则数据不因随应用
打包而自动适用应用代码的 GPL-3.0；发布含第三方规则的 APK 或源码包前，应
另行核对并遵守其传播条款。本应用按现状提供；测试说明不限制开源许可证授予
的权利。
