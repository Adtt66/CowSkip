plugins {
    id("com.android.application")
    /*
     * AGP 9 内置 Kotlin 支持，不再需要 `org.jetbrains.kotlin.android`。
     * 保留它会直接报 "The 'org.jetbrains.kotlin.android' plugin is no longer
     * required for Kotlin support since AGP 9.0"。
     * Kotlin 版本在顶层 build.gradle.kts 的 buildscript classpath 里声明。
     */
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.sheepskip.app"
    /*
     * compileSdk 35 → 37。
     *
     * AGP 9.4.1 要求 compileSdk ≥ 36；而已升到最新的 androidx（core-ktx 1.19.1 /
     * compose 1.12.1）进一步要求 ≥ 37 —— 这两家都会在构建时直接报
     * "requires libraries and applications that depend on it to compile against
     * version 37 or later"。
     *
     * compileSdk 决定可用的编译 API；targetSdk 37 启用 Android 16/17 的目标行为。
     * 本地网络权限已按需申请，返回导航使用 AndroidX，布局自行处理系统 Insets。
     */
    compileSdk = 37

    defaultConfig {
        applicationId = "com.sheepskip.app"
        minSdk = 24
        targetSdk = 37
        /*
         * 版本号必须随每次改动递增。
         *
         * 之前一直是 versionCode = 2026121100 / versionName = "3.1.261210.01"：覆盖安装时系统认为是
         * 「同一个包」，用户换机或复制 APK 安装后根本分不清手里是哪一版 ——
         * 2026-11-06 反馈的「另一台手机默认类型全开」，排查时第一件要确认的就是版本，
         * 结果两台机器显示的都是 v1.0。
         *
         * versionName = 2.0.YYMMDD.流水号：日期用构建当天，流水号在同月递增、换月重置。
         * versionCode = yyyymmddNN：独立的当日序号，必须大于已交付版本。
         *
         * 2.0 线：versionCode 跳到 2026111901（必须 > 现网 2026111837，否则覆盖安装
         * 被系统当同版本重装，服务不重建），versionName 用 2.0 开头，一眼能分清
         * 「装的是 1.x 还是 2.0」—— 2026-11-06 那次两台机器都显示 v1.0 的排查
         * 就是版本号分不清导致的。
         */
        versionCode = 2026121100
        versionName = "3.1.261210.01"
    }

    /*
     * 2026-12-10 起改用独立发布证书 sheepskip-v2.jks（RSA 4096，证书 SHA-256 b051516a…8f2a）。
     *
     * 旧的 sheepskip-release.jks 与 ~/.android/debug.keystore 是同一把 key（5919c40e…eb5b），
     * 私钥随 Android SDK 公开分发，任何人拿它都能签出"同签名"安装包覆盖用户。已归档为
     * keystore/sheepskip-release-legacy-debug.jks，仅在生成 v3 轮换链时使用。
     *
     * 覆盖安装兼容性靠 APK Signature Scheme v3.1 的签名轮换（keystore/lineage.bin）：
     * Android 7.0–12 的验证块里仍是旧证书，可直接覆盖；13+ 用新证书 + lineage 证明。
     * 所以历史用户不需要卸载。但 lineage.bin 一经发布不可替换，丢失即全员卸载。
     *
     * 注意：Gradle 只签 v2/v3（无 lineage）。发布前必须再用 apksigner 补一次
     * --next-signer 旧 key + --lineage lineage.bin，否则 13+ 设备会签名冲突。
     */
    val releaseStorePassword = providers.gradleProperty("SHEEPSKIP_STORE_PASSWORD").orNull
    val releaseKeyPassword = providers.gradleProperty("SHEEPSKIP_KEY_PASSWORD").orNull
    val releaseKeyFile = file("../keystore/sheepskip-v2.jks")
    val hasReleaseSigning = releaseKeyFile.isFile &&
        !releaseStorePassword.isNullOrBlank() && !releaseKeyPassword.isNullOrBlank()
    signingConfigs {
        if (hasReleaseSigning) create("release") {
            // Private signing material is never required for a source recipient's debug build.
            storeFile = releaseKeyFile
            storePassword = releaseStorePassword
            keyAlias = "sheepskip"
            keyPassword = releaseKeyPassword
        }
    }

    buildTypes {
        /*
         * debug 也用发布证书：设备上装的已是新签名的包（v3.1 轮换单向，不可回退到
         * 旧 debug key），若调试包仍用 ~/.android/debug.keystore 会装不上。
         * 调试包不带 lineage，但签名与新证书一致，可以直接覆盖。
         */
        debug {
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
        }
        release {
            ndk.abiFilters += "arm64-v8a"
            // R8 裁掉没用到的图标/库代码：material-icons-extended 全量有 5000+ 图标，
            // 我们只用了 14 个；不裁剪时它占了 release 包 10MB 里的大半。
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    /*
     * 打包时的资源排除。
     *
     * BouncyCastle 的后量子（PQC）实现带着三张 Picnic 签名查找表
     * （org/bouncycastle/pqc/crypto/picnic/lowmcL{1,3,5}.bin.properties，合计 1.18 MB）。
     * 它们是 jar 里的资源文件而不是代码，R8 一个字节都不会裁。
     * 我们只用 bcpkix 生成 ADB 的 RSA 自签证书，永远走不到 PQC 分支，
     * 所以整棵 org/bouncycastle/pqc 都不必进包。
     */
    packaging {
        resources {
            excludes += "org/bouncycastle/pqc/**"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.packaging.jniLibs.useLegacyPackaging.set(true)
        variant.androidResources.ignoreAssetsPatterns.addAll(
            "gkd_v634_backup.json5",
            "gkd_v641_backup.json5",
            "rules_brand.json.bak-1122",
            "rules_brand.json.bak-1130-caiyun",
            "rules_features.json5.bak-261129",
        )
    }
}

/*
 * Kotlin 编译选项。
 *
 * AGP 9 移除了 android.kotlinOptions 这套 DSL（8.x 起就标 deprecated，
 * 9.x 直接删掉），jvmTarget 改到 Kotlin 插件自己的 compilerOptions 里设。
 * 留在 android{} 块里的话 AGP 9 会直接报 unresolved reference。
 */
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    // 厂商应用列表权限检查与按系统能力申请，不把 QUERY_ALL_PACKAGES 当运行时权限。
    implementation("com.github.getActivity:XXPermissions:28.3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    /*
     * Compose BOM 2024.12.01 → 2026.09.00。
     *
     * BOM 管的是 compose ui / foundation / material3 / animation 的一致版本，
     * 一次升级全家到 Compose 1.12.1 + Material3 1.4.0。
     * Material3 1.4.0 带上了 Expressive 那套新组件（切角形状、可变形按钮等），
     * 是 2.0 视觉改版的底座。
     */
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-text-google-fonts")
    implementation("androidx.compose.material3:material3")
    // 详情页的滑动转场（AnimatedContent / slideInHorizontally），版本由 BOM 管
    implementation("androidx.compose.animation:animation")
    /*
     * 共享元素转场（SharedTransitionLayout）。
     *
     * 注意：Compose 1.7 之后 `androidx.compose.animation:shared-element` 这个独立
     * 构件已经合并进 `animation` 主构件里，单独声明会报
     * "Could not find androidx.compose.animation:shared-element"（无版本号）。
     * 所以这里不需要额外加依赖 —— 直接用 animation 里的
     * androidx.compose.animation.SharedTransitionLayout 即可。
     */
    implementation("androidx.compose.material:material-icons-extended")
    /*
     * 毛玻璃（真·背景模糊）+ 玻璃拟态。
     *
     * Compose 自带的 Modifier.blur / RenderEffect 只能做「把自己画的东西模糊掉」，
     * 做不到「把背后的内容模糊掉」—— 而毛玻璃要的恰恰是后者。
     *
     * Haze 2.x 把效果拆成了独立构件，缺一不可：
     *   - haze       核心：抓取背景源（HazeState / hazeSource）
     *   - haze-blur  模糊效果（Modifier.hazeBlur）
     *   - haze-glass 玻璃材质：折射 + 景深模糊 + 描边高光（Modifier.hazeGlass）
     * 少任何一个都会编译失败（找不到 Modifier.hazeBlur 扩展）。
     *
     * 2.1.0 是当前最新，它自己的依赖就指向 compose 1.12.x / kotlin 2.4.21，
     * 与我们刚升的 BOM / Kotlin 完全同代，不需要额外对齐。
     */
    implementation("dev.chrisbanes.haze:haze:2.1.0")
    implementation("dev.chrisbanes.haze:haze-blur:2.1.0")
    implementation("dev.chrisbanes.haze:haze-glass:2.1.0")
    /*
     * Shizuku 通道（设计文档 6 章「特权模块」）。
     *
     * 走 Shizuku 而不是自己实现 AIDL：这两个库是普通 Android 库（不是 KMP），
     * 工具链与 minSdk 不用动。Shizuku 不可用时回退 root（su）。
     * 用法见 priv/Privilege.kt。
     */
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Same privileged Binder/input transport as the pinned GKD source; automation is API 26+ only.
    implementation("io.github.priv-kit:priv-core:0.20.0")
    implementation("io.github.priv-kit:priv-input:0.21.0")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.2")
    // newProcess 走 aidl aar 里的 IShizukuService（dev.rikka.shizuku:aidl 是上面的传递依赖）
    implementation("li.songe:json5:0.8.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.12.0")
    implementation("org.jetbrains.kotlinx:atomicfu:0.33.0")
    implementation("li.songe.expression:expression:0.1.2")
    // 配对使用 Conscrypt 的公开 TLS exporter API，不依赖系统隐藏接口。
    implementation("com.github.MuntashirAkon.spake2-java:spake2-android:2.2.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1") {
        exclude(group = "org.bouncycastle", module = "bcprov-jdk15to18")
    }
    implementation("org.bouncycastle:bcpkix-jdk18on:1.81")
    // AI transport is created only for an explicit, lifecycle-owned operation session.
    implementation("io.ktor:ktor-client-core:3.6.1")
    implementation("io.ktor:ktor-client-okhttp:3.6.1")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.4.21")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("junit:junit:4.13.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
}

/*
 * 发版前的调试总闸检查（2026-11-17）。
 *
 * 用户的要求：「每次发版前都要先关闭调试」。靠人记住是不够的 ——
 * 2026-11-17 这一轮排查就连续出了好几个调试版（v002~v007），
 * 中间忘了改回来就会带着调试输出发出去。
 *
 * 所以把它变成**构建失败**：DebugGate.SHIPPING 不是 true 就不让构建。
 * 排查期需要调试输出时，把它改成 false 构建调试包即可；
 * 准备发版时改回 true，忘了改就会在这里被拦住，而不是发到用户手机上。
 */
val shippingGateCheck by tasks.registering {
    doLast {
        val f = file("src/main/java/com/sheepskip/app/data/DebugGate.kt")
        if (!f.exists()) {
            throw GradleException("找不到 DebugGate.kt，无法校验调试总闸")
        }
        val txt = f.readText()
        val m = Regex("""const val SHIPPING\s*=\s*(true|false)""").find(txt)
        val v = m?.groupValues?.get(1) ?: "未找到"
        if (v != "true") {
            throw GradleException(
                """
                |DebugGate.SHIPPING 必须为 true 才能发版！当前是 $v。
                |调试输出（判断行 logcat / 整树 dump）会持续写系统日志，是耗电与发热来源。
                |排查完请把 app/src/main/java/com/sheepskip/app/data/DebugGate.kt 里的
                |    const val SHIPPING = false
                |改回 true 再构建。
                """.trimMargin()
            )
        }
        logger.lifecycle("发版检查通过：DebugGate.SHIPPING = true")
    }
}
tasks.named("preBuild").configure { dependsOn(shippingGateCheck) }

/**
 * 品牌规则语法校验（2026-11-23，第二版）。
 *
 * 起因：钉钉「勾选原图」修了四轮。第一轮写 `[enabled=true]` —— 选择器属性白名单里
 * 没有 enabled，整条规则编译失败、静默不命中。这才是真正需要拦的错。
 *
 * 第一版校验还拦了「方括号内写 ||」，那是**误判**：`[vid=A || vid=B]` 是 GKD 合法语法
 * （方括号内 || 表示属性「或」，订阅库里 601 处同款写法）。已撤掉。
 *
 * 现在只校验一件确定的事实：选择器里出现白名单之外的属性名。
 */
val brandRuleSyntaxCheck by tasks.registering {
    doLast {
        val f = file("src/main/assets/rules_brand.json")
        if (!f.exists()) return@doLast
        val props = setOf(
            "id", "vid", "name", "text", "desc", "clickable", "focusable", "checkable",
            "checked", "editable", "longClickable", "visibleToUser", "left", "top", "right",
            "bottom", "width", "height", "childCount", "index", "depth", "parent", "length",
            "prev", "current", "_id", "_pid"
        )
        val errs = mutableListOf<String>()
        val txt = f.readText()
        // This lightweight build check follows native matches arrays; JVM tests run the real parser/type checker.
        check(Regex("""\"id\"\s*:\s*-2026120401""").containsMatchIn(txt)) { "品牌资产必须是原生 GKD 订阅" }
        val matchesRx = Regex("""\"matches\"\s*:\s*\[((?:\s*\"(?:[^\"\\]|\\.)*\"\s*,?)*)\]""")
        val stringRx = Regex("""\"((?:[^\"\\]|\\.)*)\"""")
        matchesRx.findAll(txt).forEach { matches ->
            stringRx.findAll(matches.groupValues[1]).forEach { selector ->
                val sel = selector.groupValues[1]
                Regex("""\[([a-zA-Z_][a-zA-Z0-9_]*)\s*[=<>~*^$!]""").findAll(sel).forEach { pm ->
                    val prop = pm.groupValues[1]
                    if (prop !in props) errs += "原生选择器用了不支持的属性 [$prop]"
                }
            }
        }
        if (errs.isNotEmpty()) {
            throw GradleException("rules_brand.json 选择器语法错误：\n" + errs.joinToString("\n"))
        }
        logger.lifecycle("品牌规则语法校验通过")
    }
}
tasks.named("preBuild").configure { dependsOn(brandRuleSyntaxCheck) }

/**
 * 内置规则库版本一致性校验（2026-11-23）。
 *
 * 起因：assets/gkd.json5 已经换成 v641/v642，但 rules_meta.json 里的 gkdVersion
 * 还停在 637 —— 界面版本行、运行日志的 `assets=` 读的都是 meta，于是显示和实际
 * **长期不一致**，用户以为规则更新了，其实看到的还是旧版本号。
 *
 * 换库时只要走 update/sync_builtin_rules.py 就会同步两边；这里在构建期再兜一道，
 * 对不上就直接失败，避免「换了库忘了改 meta」再发生一次。
 */
val builtinRuleVersionCheck by tasks.registering {
    doLast {
        val json5 = file("src/main/assets/gkd.json5")
        val meta = file("src/main/assets/rules_meta.json")
        if (!json5.exists() || !meta.exists()) return@doLast
        // 只在头部找 version: N（json5 全文 1.4MB，全量解析没必要）
        val head = json5.readText().take(4000)
        val v = Regex("""version\s*:\s*(\d+)""").find(head)?.groupValues?.get(1)?.toIntOrNull()
        if (v == null) {
            throw GradleException("无法从 assets/gkd.json5 头部读出 version")
        }
        val mv = Regex(""""gkdVersion"\s*:\s*(\d+)""")
            .find(meta.readText())?.groupValues?.get(1)?.toIntOrNull()
        if (mv != v) {
            throw GradleException(
                """
                |内置规则库版本不一致：gkd.json5 = v$v，rules_meta.json = v$mv
                |请运行 update/sync_builtin_rules.py 同步（它会同时更新两个文件）。
                |""".trimMargin()
            )
        }
        logger.lifecycle("内置规则库版本校验通过：v$v")
    }
}
tasks.named("preBuild").configure { dependsOn(builtinRuleVersionCheck) }
