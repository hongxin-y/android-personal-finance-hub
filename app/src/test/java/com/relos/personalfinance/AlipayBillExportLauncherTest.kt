package com.relos.personalfinance

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlipayBillExportLauncherTest {
    @Test
    fun billIntentTargetsTheAlipayBillEntryPoint() {
        val intent = AlipayBillExportLauncher.billPageIntent()

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(AlipayBillExportLauncher.BILL_PAGE_URI, intent.dataString)
        assertEquals(AlipayBillExportLauncher.ALIPAY_PACKAGE, intent.`package`)
    }

    @Test
    fun appIntentIsAConservativeFallback() {
        val intent = AlipayBillExportLauncher.appIntent()

        assertEquals(Intent.ACTION_MAIN, intent.action)
        assertTrue(intent.categories.orEmpty().contains(Intent.CATEGORY_LAUNCHER))
        assertEquals(AlipayBillExportLauncher.ALIPAY_PACKAGE, intent.`package`)
    }

    @Test
    fun legacyBillIntentKeepsASecondKnownRoute() {
        val intent = AlipayBillExportLauncher.legacyBillPageIntent()

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(AlipayBillExportLauncher.LEGACY_BILL_PAGE_URI, intent.dataString)
        assertEquals(AlipayBillExportLauncher.ALIPAY_PACKAGE, intent.`package`)
    }
}
