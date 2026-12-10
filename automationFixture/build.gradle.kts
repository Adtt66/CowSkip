plugins { id("com.android.application") }
android {
    namespace = "li.gkd.a11y.fixture"
    compileSdk = 37
    defaultConfig { applicationId = "li.gkd.a11y.fixture"; minSdk = 24; targetSdk = 35; versionCode = 1; versionName = "automation-fixture" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
