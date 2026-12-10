package com.sheepskip.app
import com.sheepskip.app.data.RunLog

/**
 * root 备用通道。
 *
 * 2026-11-06 用户的机器已经刷上 KernelSU（`/system/bin/su` 存在）。
 * 有了它，很多「普通应用拿不到」的写操作都能绕过：
 *
 *   - 写 `Settings.Secure` 不再依赖 `WRITE_SECURE_SETTINGS`（那个权限会被
 *     ColorOS 的「禁用系统优化」收回、被 OTA 重置）；
 *   - 可以直接改 `/data/adb` 下的模块、改系统属性。
 *
 * 调用 `su` 会弹 KernelSU 的授权框，所以这里做了两件事：
 *  1. 结果缓存（一次探测，进程内复用），避免反复 fork；
 *  2. 全部走后台线程，绝不阻塞主线程。
 *
 * **必须明白一件事**：su 只在有 root 的设备上才有意义。没有 root 时
 * `Runtime.exec("su")` 会抛 IOException 或直接退出码非 0，这里全部捕获，
 * 行为退化成「什么都没做」，调用方按返回值判断即可。
 */
object RootShell {

    @Volatile
    private var probed = false

    @Volatile
    private var usable = false

    /** 探测成功的那个 su 路径，后续复用 */
    @Volatile
    private var WORKING_SU: String? = null

    /** 依次尝试的 su 位置（KernelSU / Magisk / 老式 xbin 都覆盖） */
    private val SU_CANDIDATES = listOf(
        "su", "/system/bin/su", "/system/xbin/su",
        "/sbin/su", "/debug_ramdisk/su", "/data/adb/ksu/bin/su"
    )

    /** 有没有可用的 root（会缓存结果，第一次调用可能弹授权框） */
    fun available(): Boolean {
        if (probed) return usable
        synchronized(this) {
            if (probed) return usable
            /*
             * 逐个试 su 的位置。
             *
             * KernelSU 的 `/system/bin/su` 是个真文件，但它依赖 /data/adb/ksu/lib 下的
             * 动态库 —— 普通应用（untrusted_app 域）访问不了那个路径，会直接
             * "exec failed: No such file or directory"。所以不能只试一个名字。
             */
            usable = SU_CANDIDATES.any { path -> try {
                val p = Runtime.getRuntime().exec(arrayOf(path, "-c", "id"))
                val out = p.inputStream.bufferedReader().use { it.readText() }
                val code = p.waitFor()
                if (code == 0 && out.contains("uid=0")) {
                    WORKING_SU = path
                    true
                } else false
            } catch (_: Exception) {
                false
            } }
            probed = true
            RunLog.i("ROOT available=$usable")
            return usable
        }
    }

    /** 执行一条 shell 命令（root 身份）。阻塞，**不要在主线程调**。 */
    fun exec(cmd: String): Boolean {
        if (!available()) return false
        return try {
            val p = Runtime.getRuntime().exec(arrayOf(WORKING_SU ?: "su", "-c", cmd))
            val code = p.waitFor()
            if (code != 0) {
                val err = p.errorStream.bufferedReader().use { it.readText() }.trim()
                RunLog.w("ROOT cmd failed($code): $err")
            }
            code == 0
        } catch (e: Exception) {
            RunLog.w("ROOT exec failed: ${e.message}")
            false
        }
    }

    /** 后台线程执行，不关心结果 */
    fun execAsync(cmd: String) {
        Thread { exec(cmd) }.start()
    }
}
