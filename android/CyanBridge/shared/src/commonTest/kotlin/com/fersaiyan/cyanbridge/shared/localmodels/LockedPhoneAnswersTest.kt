package com.fersaiyan.cyanbridge.shared.localmodels

import com.fersaiyan.cyanbridge.shared.localmodels.LockedPhoneAnswers.Plan
import kotlin.test.Test
import kotlin.test.assertEquals

class LockedPhoneAnswersTest {
    private val small = 700_000_000L
    private val gemma = 2_700_000_000L

    @Test
    fun aLocalQuestionNeverGoesToTheCloudWithoutAUserSetting() {
        assertEquals(Plan.WAIT_FOR_APP, LockedPhoneAnswers.plan(gemma, ramGb = 8.0, backgroundSecondsLeft = 29.0, cloudAllowed = false))
        assertEquals(Plan.CLOUD, LockedPhoneAnswers.plan(gemma, ramGb = 8.0, backgroundSecondsLeft = 29.0, cloudAllowed = true))
    }

    @Test
    fun aSmallModelAnswersOnTheCpuWhileThereIsTime() {
        assertEquals(Plan.CPU, LockedPhoneAnswers.plan(small, ramGb = 8.0, backgroundSecondsLeft = 29.0, cloudAllowed = true))
        assertEquals(Plan.WAIT_FOR_APP, LockedPhoneAnswers.plan(small, ramGb = 8.0, backgroundSecondsLeft = 9.0, cloudAllowed = false))
        assertEquals(Plan.WAIT_FOR_APP, LockedPhoneAnswers.plan(0L, ramGb = 8.0, backgroundSecondsLeft = 29.0, cloudAllowed = false))
    }
}
