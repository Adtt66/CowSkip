package com.sheepskip.app.engine

/** 本包功能规则使用原生GKD参数，保留历史ID以兼容已有组开关与禁用记录。 */
internal object BuiltinFeatureRules {
    fun load(raw: String): Map<String, List<Rule>> = GkdNativeLoader.load(raw).byApp.mapValues { (pkg, rules) ->
        rules.map { rule ->
            if (pkg == "com.alibaba.android.rimet" && rule.groupName == "功能类-查看原图")
                rule.copy(id = "brand_dingtalk_view_original").also { it.inheritRuntimeFrom(rule) }
            else rule
        }
    }
}
