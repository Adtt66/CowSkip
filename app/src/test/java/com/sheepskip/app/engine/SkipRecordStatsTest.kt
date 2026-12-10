package com.sheepskip.app.engine

import com.sheepskip.app.data.Settings
import com.sheepskip.app.data.SkipRecord
import com.sheepskip.app.data.SplashRecordMerger
import com.sheepskip.app.data.skipStatsByType
import com.sheepskip.app.data.typeKeys
import com.sheepskip.app.data.isAdSkip
import org.junit.Assert.*
import org.junit.Test

class SkipRecordStatsTest {
    private fun record(session: String = "launch-1", type: String = "splash", time: Long = 1000L,
        ruleId: String = "douban-step-1", pkg: String = "com.douban.frodo") =
        SkipRecord(pkg, "豆瓣", time, "splash", "坐标点击", ruleId,
            groupName = "开屏广告", skipType = type, splashSession = session)

    @Test fun independentHitLedgerRestoresAllGroupsAndDoesNotReplayHistory() {
        var disk: String? = null
        var reads = 0
        val feature = record(type = "feature", time = 2000).copy(category = "inapp", groupName = "功能类-自动原图")
        val update = record(type = "update", time = 3000).copy(category = "popup", groupName = "更新提示-关闭")
        val ledger = com.sheepskip.app.data.RuleHitLedger({ disk }, { disk = it }, { reads++; listOf(record(), feature, update) })
        assertEquals(3, ledger.load().size)
        ledger.record(feature.copy(time = 5000))
        ledger.record(feature.copy(time = 4000))
        assertEquals(1, reads)
        val restored = com.sheepskip.app.data.RuleHitLedger({ disk }, { disk = it }, { error("must not seed twice") })
        val groups = restored.load()
        val types = com.sheepskip.app.data.hitStatsByType(feature.pkg, groups)
        assertEquals(3, types["feature"]?.count)
        assertEquals(5000L, types["feature"]?.lastTime)
        assertEquals(1, types["update"]?.count)
        assertFalse(feature.isAdSkip())
        assertFalse(update.isAdSkip())
        assertTrue(record().isAdSkip())
        val stats = com.sheepskip.app.data.hitStatsByGroup(feature.pkg, groups, emptyList())
        assertEquals(3, stats[feature.groupName]?.count)
        assertEquals(5000L, stats[feature.groupName]?.lastTime)
        assertTrue(com.sheepskip.app.data.hitStatsByType("wrong.pkg", groups).isEmpty())
    }

    @Test fun hitLedgerWriteFailureKeepsPreviousSnapshotAndNeverPretendsSuccess() {
        var disk: String? = null
        var fail = false
        val ledger = com.sheepskip.app.data.RuleHitLedger({ disk }, { if (fail) error("disk failure"); disk = it })
        ledger.record(record())
        val before = disk
        fail = true
        assertThrows(IllegalStateException::class.java) { ledger.record(record(time = 9000)) }
        assertEquals(before, disk)
        assertEquals(1, ledger.load().single().count)
        assertEquals(1000L, ledger.load().single().lastTime)
    }

    @Test fun nonAdHistoryUsesItsOwnTypeNotTheCoarsePopupCategory() {
        for (type in listOf("teen", "update", "review", "notify", "location", "permission", "feature", "other")) {
            assertFalse(record(type = type).copy(category = "popup").isAdSkip())
        }
        for (type in listOf("splash", "global_splash", "local_ad", "full_ad", "segment_ad"))
            assertTrue(record(type = type).isAdSkip())
    }

    @Test fun doubanStepsCountOnceWithoutChangingActionReceipts() {
        val merger = SplashRecordMerger()
        val first = merger.merge(record())
        val second = merger.merge(record(time = 2500L, ruleId = "douban-step-2"))
        assertTrue(first.isNew)
        assertFalse(second.isNew)
        assertEquals("douban-step-2", second.record.ruleId)
        assertEquals(2500L, second.record.time)
        assertEquals(setOf("splash"), second.record.hitTypes)
    }

    @Test fun freshLaunchCountsEvenIfItHappensImmediately() {
        val merger = SplashRecordMerger()
        assertTrue(merger.merge(record()).isNew)
        assertTrue(merger.merge(record(session = "launch-2", time = 1001)).isNew)
    }

    @Test fun sameLaunchDoesNotDependOnArbitrarySeconds() {
        val merger = SplashRecordMerger()
        merger.merge(record())
        assertFalse(merger.merge(record(time = 18000)).isNew)
    }

    @Test fun globalAndDedicatedHitsAreBothIncludedButCountAsOneAd() {
        val merger = SplashRecordMerger()
        merger.merge(record())
        val result = merger.merge(record(type = Settings.GLOBAL_SPLASH_TYPE, time = 2000,
            ruleId = "gkd:global:0:0:0"))
        assertFalse(result.isNew)
        val stats = skipStatsByType("com.douban.frodo", listOf(result.record), emptyList())
        assertEquals(1, stats["splash"]?.count)
        assertEquals(1, stats[Settings.GLOBAL_SPLASH_TYPE]?.count)
        assertEquals(2000L, stats[Settings.GLOBAL_SPLASH_TYPE]?.lastTime)
    }

    @Test fun nonSplashAndLegacyRecordsAreNeverGuessedIntoASession() {
        val merger = SplashRecordMerger()
        repeat(2) { assertTrue(merger.merge(record().copy(category = "popup")).isNew) }
        repeat(2) { assertTrue(merger.merge(record(session = "")).isNew) }
    }

    @Test fun callbackForAnotherAppCannotMergeWithOldOwner() {
        val merger = SplashRecordMerger()
        merger.merge(record())
        assertTrue(merger.merge(record(pkg = "another.app")).isNew)
        assertFalse(merger.merge(record(ruleId = "late-douban-step")).isNew)
    }

    @Test fun statsUseExactAppTypeAndMaximumTimestampRegardlessOfOrder() {
        val records = listOf(record(time = 9000), record(session = "2", time = 2000),
            record(pkg = "another.app", time = 10000),
            record(type = "teen", session = "3", time = 6000).copy(category = "popup"))
        val stats = skipStatsByType("com.douban.frodo", records, emptyList())
        assertEquals(2, stats["splash"]?.count)
        assertEquals(9000L, stats["splash"]?.lastTime)
        assertEquals(1, stats["teen"]?.count)
        assertEquals(6000L, stats["teen"]?.lastTime)
    }

    @Test fun oldGlobalRecordNeedsNoAppSpecificRule() {
        val old = record(ruleId = "gkd:global:0:0:0").copy(skipType = "", groupName = "", splashSession = "")
        assertEquals(setOf(Settings.GLOBAL_SPLASH_TYPE), old.typeKeys())
        assertEquals(1, skipStatsByType(old.pkg, listOf(old), emptyList())[Settings.GLOBAL_SPLASH_TYPE]?.count)
    }

    @Test fun recordedTypeSurvivesRuleRenameOrDeletion() {
        val old = record(type = "teen").copy(category = "popup", groupName = "青少年模式-关闭")
        assertEquals(setOf("teen"), old.typeKeys())
        assertEquals(setOf("teen"), old.copy(skipType = "").typeKeys())
        assertEquals(setOf("global_splash", "splash"),
            old.copy(hitTypes = setOf("global_splash", "splash")).typeKeys())
    }
}
