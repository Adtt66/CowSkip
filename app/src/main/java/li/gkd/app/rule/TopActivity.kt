package li.gkd.app.rule

data class TopActivity(
    val appId: String = "com.android.systemui",
    val activityId: String? = null,
    val number: Int = 0,
) {
    val shortActivityId: String?
        get() = activityId?.let { if (it.startsWith("$appId.")) it.removePrefix(appId) else it }

    fun format(): String = "$appId/$shortActivityId/$number"

    fun sameAs(appId: String, activityId: String?): Boolean =
        this.appId == appId && this.activityId == activityId
}
