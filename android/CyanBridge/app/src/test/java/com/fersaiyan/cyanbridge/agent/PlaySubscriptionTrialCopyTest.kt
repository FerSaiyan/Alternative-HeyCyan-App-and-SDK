package com.fersaiyan.cyanbridge.agent

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.fersaiyan.cyanbridge.shared.billing.ProPeriodUnit
import com.fersaiyan.cyanbridge.shared.billing.ProStoreTrial
import com.fersaiyan.cyanbridge.shared.ui.pro.trialFreeLabel
import com.fersaiyan.cyanbridge.shared.ui.pro.trialGiftLine
import com.fersaiyan.cyanbridge.shared.ui.pro.trialHeadline
import com.fersaiyan.cyanbridge.shared.ui.pro.trialStartLabel
import com.fersaiyan.cyanbridge.shared.ui.pro.trialStartWithLabel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The paywall's free-trial sentences, resolved from the shared string resources. */
@RunWith(RobolectricTestRunner::class)
class PlaySubscriptionTrialCopyTest {
    private val cheap = ProStoreTrial(1, ProPeriodUnit.MONTH, "R$ 5,99", ProPeriodUnit.MONTH)
    private val gift = ProStoreTrial(2, ProPeriodUnit.MONTH, "R$ 29,99", ProPeriodUnit.MONTH, gift = true)
    private val week = ProStoreTrial(7, ProPeriodUnit.DAY, "$4.99", ProPeriodUnit.YEAR)
    private val year = ProStoreTrial(1, ProPeriodUnit.YEAR, "$4.99", null)

    private fun render(): List<String> {
        val out = mutableListOf<String>()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            out.clear()
            out += listOf(
                trialHeadline(cheap), trialStartLabel(cheap),
                trialHeadline(gift), trialStartLabel(gift), trialGiftLine(2, "Standard"),
                trialHeadline(week), trialStartLabel(week),
                trialHeadline(year), trialStartLabel(year),
                trialFreeLabel(1), trialStartWithLabel(1, "Asaas"), trialStartWithLabel(2, "Paddle"),
            )
        }
        repeat(5) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(100)
        }
        return out
    }

    @Test
    fun englishCopy() {
        assertEquals(
            listOf(
                "1 month free, then R$ 5,99/month", "Start free month",
                "2 months free, then R$ 29,99/month", "Start 2 free months", "Christmas gift: 2 months of Pro Standard free",
                "7 days free, then $4.99/year", "Start free trial",
                "12 months free, then $4.99", "Start 12 free months",
                "1 month free", "Start free month with Asaas", "Start 2 free months with Paddle",
            ),
            render(),
        )
    }

    @Test
    @Config(qualifiers = "pt-rBR")
    fun brazilianPortugueseCopy() {
        val copy = render()
        assertEquals("1 mês grátis, depois R$ 5,99/mês", copy[0])
        assertEquals("Começar o mês grátis", copy[1])
        assertEquals("Começar 2 meses grátis", copy[3])
        assertEquals("Presente de Natal: 2 meses de Pro Standard grátis", copy[4])
        assertEquals("Começar o mês grátis com Asaas", copy[10])
    }
}
