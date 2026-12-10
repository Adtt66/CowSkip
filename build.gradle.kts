/*
 * 2.0 工具链。
 *
 * 升级要点（2026-11-19）：
 *   - AGP 8.7.3 → 9.4.1。AGP 9 起内置了 Kotlin 支持，不再需要
 *     `org.jetbrains.kotlin.android` 插件；Kotlin 版本改由下面的 buildscript
 *     classpath 声明（官方做法，见 kotl.in/gradle/agp-built-in-kotlin）。
 *   - Kotlin 2.0.21 → 2.4.21。Compose 编译器插件必须与 Kotlin 主版本严格同版本，
 *     否则报 "Compose Compiler requires Kotlin version X but you appear to be using Y"。
 *   - Gradle 必须 ≥ 9.6（AGP 9.4.1 的硬性下限），本机装的是 9.9.1。
 *
 * 为什么 Kotlin 版本写在 buildscript 而不是 plugins 里：
 * AGP 9 内置 Kotlin 默认只带 KGP 2.2.10，要更高的版本只能按官方文档在顶层
 * buildscript.dependencies 里声明 —— 插件块里写 version 会被 AGP 忽略。
 */
buildscript {
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}

plugins {
    id("com.android.application") version "9.4.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.21" apply false
}
