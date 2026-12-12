package com.fersaiyan.cyanbridge.shared.ui.pro

import androidx.compose.runtime.Composable
import com.fersaiyan.cyanbridge.shared.billing.ProPeriodUnit
import com.fersaiyan.cyanbridge.shared.billing.ProStoreTrial
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** The free length as the paywall says it: years in months, everything else as the store gave it. */
internal fun ProStoreTrial.displayLength(): Pair<Int, ProPeriodUnit> = when (freeUnit) {
    ProPeriodUnit.YEAR -> freeCount * 12 to ProPeriodUnit.MONTH
    else -> freeCount to freeUnit
}

/** "1 month", "2 months", "7 days". */
@OptIn(ExperimentalResourceApi::class)
@Composable
internal fun trialLength(trial: ProStoreTrial): String {
    val (count, unit) = trial.displayLength()
    return when (unit) {
        ProPeriodUnit.DAY -> pluralStringResource(Res.plurals.pro_trial_days, count, count)
        ProPeriodUnit.WEEK -> pluralStringResource(Res.plurals.pro_trial_weeks, count, count)
        else -> pluralStringResource(Res.plurals.pro_trial_months, count, count)
    }
}

/** "1 month free, then R$ 5,99/month". */
@OptIn(ExperimentalResourceApi::class)
@Composable
fun trialHeadline(trial: ProStoreTrial): String {
    val price = when (trial.recurringUnit) {
        ProPeriodUnit.MONTH -> stringResource(Res.string.pro_trial_price_per_month, trial.recurringPrice)
        ProPeriodUnit.YEAR -> stringResource(Res.string.pro_trial_price_per_year, trial.recurringPrice)
        ProPeriodUnit.WEEK -> stringResource(Res.string.pro_trial_price_per_week, trial.recurringPrice)
        else -> trial.recurringPrice
    }
    return stringResource(Res.string.pro_trial_then_price, trialLength(trial), price)
}

/** "Christmas gift: 2 months of Pro Standard free" (server-granted offers only). */
@OptIn(ExperimentalResourceApi::class)
@Composable
fun trialGiftLine(months: Int, planName: String): String =
    stringResource(Res.string.pro_trial_gift, pluralStringResource(Res.plurals.pro_trial_months, months, months), planName)

/** "1 month free" (a plan whose web checkout has a trial). */
@OptIn(ExperimentalResourceApi::class)
@Composable
fun trialFreeLabel(months: Int): String =
    stringResource(Res.string.pro_trial_free, pluralStringResource(Res.plurals.pro_trial_months, months, months))

/** "Start free month", "Start 2 free months". */
@OptIn(ExperimentalResourceApi::class)
@Composable
fun trialStartMonthsLabel(months: Int): String = pluralStringResource(Res.plurals.pro_trial_start_months, months, months)

/** "Start free month with Asaas". */
@OptIn(ExperimentalResourceApi::class)
@Composable
fun trialStartWithLabel(months: Int, provider: String): String =
    pluralStringResource(Res.plurals.pro_trial_start_months_with, months, months, provider)

/** "Start free month", "Start 2 free months"; other lengths keep "Start free trial". */
@OptIn(ExperimentalResourceApi::class)
@Composable
fun trialStartLabel(trial: ProStoreTrial): String {
    val (count, unit) = trial.displayLength()
    return if (unit == ProPeriodUnit.MONTH) trialStartMonthsLabel(count) else stringResource(Res.string.pro_start_free_trial)
}
