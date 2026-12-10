package com.sheepskip.app

/** 连接、占位及完成只在主线程变更；后台只读取连接身份。 */
internal class ServiceStartupState {
    class Connection
    class Attempt(val connection: Connection, val retry: Boolean)

    @Volatile var connection: Connection? = null
        private set
    private var inFlight: Attempt? = null
    private var published = false
    private var failed = false
    private var lastRetryAt: Long? = null

    fun connect(): Connection {
        disconnect()
        return Connection().also { connection = it }
    }

    fun disconnect() {
        connection = null
        inFlight = null
        published = false
        failed = false
        lastRetryAt = null
    }

    fun request(now: Long): Attempt? {
        val current = connection ?: return null
        if (inFlight != null || published) return null
        val previousRetry = lastRetryAt
        if (previousRetry != null && now - previousRetry < 10_000L) return null
        if (failed) lastRetryAt = now
        return Attempt(current, retry = failed).also { inFlight = it }
    }

    /** 旧代次或旧尝试的回调不能释放当前占位。 */
    fun complete(attempt: Attempt, success: Boolean): Boolean {
        if (inFlight !== attempt) return false
        inFlight = null
        published = success
        failed = !success
        return true
    }
}
