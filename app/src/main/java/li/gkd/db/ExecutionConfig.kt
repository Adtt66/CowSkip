package li.gkd.db

// Database-independent host values consumed by GKD's resolved execution objects.
data class SubsItem(val id: Long, val order: Int = 0)
open class SubsGroupConfig(open val exclude: String = "")
class SubsGlobalGroupConfig(override val exclude: String = "", val matchAnyApp: Boolean? = null) : SubsGroupConfig(exclude)
object RuleGroupType { const val App = 2; const val Global = 3 }
object SubscriptionIds { fun isLocal(id: Long) = id < 0 }
