package com.mejdi14.kmp_ar_playground

import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SharedUICommonTest {

    @Test
    fun onlyAUsableCameraCanClearRecoveryGuidance() {
        assertNull(TrackingStatus.TRACKING.guidance())
        val warnings = TrackingStatus.entries.filter { it != TrackingStatus.TRACKING }
        assertTrue(warnings.all { !it.guidance().isNullOrBlank() })
        assertTrue(TrackingStatus.RELOCALIZING.guidance()!!.contains("original view"))
    }
}
