package com.sheepskip.app.data

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.security.MessageDigest

/**
 * 安装来源校验：确认当前 APK 是由官方证书签出的，而不是被重新打包分发的改版。
 *
 * 只提高冒充成本，不是防破解手段 —— 改动者可以直接把这段判断一并删掉。
 * 它挡的是「随手拆包改两行就发出去」这类低成本行为，并在日志里留下痕迹。
 */
object SignatureCheck {

    /**
     * keystore/sheepskip-v2.jks 的证书 SHA-256（小写、无冒号）。
     *
     * 以后旋转签名（换新的 keystore）时必须同步改这里，否则正版会被判成改版、
     * 跳过功能直接停摆。换签名与改这一行是同一件事，不能只做一半。
     */
    private const val OFFICIAL_CERT_SHA256 =
        "b051516adb0c13b1f8e867dfd87f50fca30c532638962255f5fc0b1d081f8f2a"

    fun isOfficial(context: Context): Boolean = try {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            info.signingInfo?.apkContentsSigners?.any { it.sha256Hex() == OFFICIAL_CERT_SHA256 } == true
        } else {
            @Suppress("DEPRECATION")
            val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            @Suppress("DEPRECATION")
            info.signatures?.any { it.sha256Hex() == OFFICIAL_CERT_SHA256 } == true
        }
    } catch (error: Exception) {
        // 读不到就按不可信处理：宁可少一个跳过功能，也不放行来源不明的包。
        false
    }

    private fun Signature.sha256Hex(): String =
        MessageDigest.getInstance("SHA-256").digest(toByteArray())
            .joinToString("") { "%02x".format(it) }
}
