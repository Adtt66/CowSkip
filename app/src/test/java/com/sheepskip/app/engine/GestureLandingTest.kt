package com.sheepskip.app.engine

import org.junit.Assert.*
import org.junit.Test

/** 落点只判合法性、不裁剪：微博 2026-11-29 现场坐标直接固化在这里。 */
class GestureLandingTest {
    @Test fun weiboIndexHitStaysLegalWhenDisplayIsTallerThanResourceMetrics() {
        // 现场：索引命中中心 (972,2225)，resources.displayMetrics 只有 2142 高。
        assertFalse(GestureLanding.inside(972f, 2225f, 1289, 2142))
        assertTrue(GestureLanding.inside(972f, 2225f, 1289, 2340))
    }

    @Test fun boundaryIsInclusiveAtLastPixelAndRejectsNegative() {
        assertTrue(GestureLanding.inside(0f, 0f, 1080, 2340))
        assertTrue(GestureLanding.inside(1079f, 2339f, 1080, 2340))
        assertFalse(GestureLanding.inside(1080f, 2339f, 1080, 2340))
        assertFalse(GestureLanding.inside(1079f, 2340f, 1080, 2340))
        assertFalse(GestureLanding.inside(-1f, 100f, 1080, 2340))
        assertFalse(GestureLanding.inside(100f, -0.5f, 1080, 2340))
    }

    @Test fun unknownSizeDoesNotInventAnUpperBound() {
        assertTrue(GestureLanding.inside(9999f, 9999f, 0, 0))
        assertFalse(GestureLanding.inside(-1f, 10f, 0, 0))
        assertTrue(GestureLanding.inside(5000f, 10f, 0, 2340))
        assertFalse(GestureLanding.inside(5000f, 10f, 1080, 0))
    }
}
