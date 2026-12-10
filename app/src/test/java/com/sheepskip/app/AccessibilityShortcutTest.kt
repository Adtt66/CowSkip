package com.sheepskip.app

import org.junit.Assert.assertEquals
import org.junit.Test

class AccessibilityShortcutTest {
    private val target = "com.sheepskip.app/com.google.android.accessibility.selecttospeak.SelectToSpeakService"
    private val legacy = "com.sheepskip.app/com.sheepskip.app.SkipService"

    @Test
    fun explicitRestoreSelectsOnlySheepSkipInsteadOfLeavingTalkBackInChooser() {
        val result = AccessibilityShortcut.mergeTargets(
            "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService:$legacy",
            target,
            legacy
        )
        assertEquals(
            target,
            result
        )
    }

    @Test
    fun removesDuplicateCurrentTarget() {
        val result = AccessibilityShortcut.mergeTargets(
            "$target:$target:other/service",
            target,
            legacy
        )
        assertEquals(target, result)
    }

    @Test
    fun nullAndBlankListsBecomeOnlyMainTarget() {
        assertEquals(target, AccessibilityShortcut.mergeTargets(null, target, legacy))
        assertEquals(target, AccessibilityShortcut.mergeTargets("null:: ", target, legacy))
    }
}
