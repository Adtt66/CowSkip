package com.sheepskip.app.engine

/**
 * 跳过类型体系。
 *
 * 这里的每一项都对应 GKD 订阅顶层 `categories` 里的一个分类, **按中文名一一对应**。
 * 用户在 GKD 里看到的分类, 与他在应用详情页看到的开关必须是同一套, 否则规则库换版、
 * 用户在两边对照排查时,「局部广告」和「全屏广告」这种近义名会直接对不上号。
 *
 * 为什么按**名字**而不是按编号:
 *
 * GKD 的分类编号在**不同订阅之间并不一致** ——
 *   - 官方默认订阅: 0 开屏 / 1 青少年 / 2 更新 / 3 评价 / 4 通知 / **5 定位** / -1 权限 /
 *     6 局部 / 7 全屏 / 8 分段 / 9 功能类
 *   - AIsouler 订阅: 0 开屏 / 1 青少年 / 2 更新 / 3 评价 / 4 通知 / **5 权限** / 6 局部 /
 *     7 全屏 / 8 分段 / 9 功能类 / **10 其他**
 * 同一个编号 5 在两边指的不是一回事 (官方是「定位提示」, AIsouler 是「权限提示」),
 * 还有「定位提示」与「其他」两边各有一边没有。所以编号只能当参考, **认名字才靠谱**。
 *
 * 这一套现在是两份订阅的**并集** (12 类)。缺哪一类, 对应的应用详情页就显示「暂无」,
 * 不会凭空多出规则, 也不会把两类混成一类。
 *
 * `key` 与 `label` 的分工:
 *   - [key] 是本地存储 / 规则文件里用的短名, 可读、可写进 SharedPreferences;
 *   - [label] 是界面上的中文名, 与 GKD 分类名一致。
 */
enum class SkipType(val key: String, val label: String, val icon: String) {
    SPLASH("splash", "开屏广告", "⏭"),
    TEEN("teen", "青少年模式", "🌿"),
    UPDATE("update", "更新提示", "⬆"),
    REVIEW("review", "评价提示", "★"),
    NOTIFY("notify", "通知提示", "🔔"),
    LOCATION("location", "定位提示", "📍"),
    PERMISSION("permission", "权限提示", "🔐"),
    LOCAL_AD("local_ad", "局部广告", "▤"),
    FULL_AD("full_ad", "全屏广告", "▣"),
    SEGMENT_AD("segment_ad", "分段广告", "◫"),
    FEATURE("feature", "功能类", "⚙"),
    OTHER("other", "其他", "⋯");

    companion object {
        /** 老版本写过磁盘的类型 key, 读出来先归一到新 key 再用 */
        private val LEGACY = mapOf(
            "popup" to FULL_AD.key,      // 老「弹窗广告」= 全屏广告
            "gesture" to FEATURE.key,    // 老「手势点击」= 功能类
            "countdown" to SPLASH.key,   // 老「圆形倒计时」本来属于开屏
            "ad" to LOCAL_AD.key,
        )

        /** GKD 分类中文名 -> 本地类型。两份订阅的分类名都在这里登记 */
        private val BY_GKD_NAME = mapOf(
            "开屏广告" to SPLASH,
            "青少年模式" to TEEN,
            "更新提示" to UPDATE,
            "评价提示" to REVIEW,
            "通知提示" to NOTIFY,
            "定位提示" to LOCATION,
            "权限提示" to PERMISSION,
            "局部广告" to LOCAL_AD,
            "全屏广告" to FULL_AD,
            "分段广告" to SEGMENT_AD,
            "功能类" to FEATURE,
            "其他" to OTHER,
        )

        /** 把任何历史版本的 key 映射到当前 key; 未知值原样返回 */
        fun normalize(key: String): String = LEGACY[key] ?: key

        fun of(key: String): SkipType? {
            val k = normalize(key)
            return entries.firstOrNull { it.key == k }
        }

        /** 按 GKD 分类名 (中文) 取类型; 不是已知分类返回 null */
        fun byGkdName(name: String): SkipType? {
            val n = name.trim()
            if (n.isEmpty()) return null
            BY_GKD_NAME[n]?.let { return it }
            // 兼容「分类名-描述」这种写法: 取第一个破折号前面的部分
            val head = n.substringBefore('-').trim()
            return BY_GKD_NAME[head]
        }
    }
}
