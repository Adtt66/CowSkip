package li.gkd.app.settings

import kotlinx.serialization.Serializable

@Serializable
enum class AutomatorMode(val value: Int) { A11y(1), Automation(2) }
