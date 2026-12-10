# Keep accessibility service entry points
#
# 注意包名是 com.sheepskip（1.x 的 proguard 里写成了 com.lightskip，
# 与真实包名对不上，那两条规则实际一直没生效 —— 2.0 改正）。
-keep class com.sheepskip.app.SkipService { *; }
-keep class com.google.android.accessibility.selecttospeak.SelectToSpeakService { *; }
-keep class com.sheepskip.app.engine.** { *; }

# Shizuku 通道（设计文档 6 章）
# AIDL 接口与实现是 binder 反射入口，混淆后 Shizuku 侧找不到实现。
-keep class moe.shizuku.server.** { *; }
-keep interface moe.shizuku.server.** { *; }
-keep class rikka.shizuku.** { *; }
-keep class com.sheepskip.app.priv.** { *; }

# Conscrypt contains adapters for Android < 21; this app has minSdk 24.
-dontwarn com.android.org.conscrypt.SSLParametersImpl
-dontwarn org.apache.harmony.xnet.provider.jsse.SSLParametersImpl
