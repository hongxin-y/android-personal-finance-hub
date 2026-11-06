package com.relos.personalfinance

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Opens the Alipay bill export entry point.
 *
 * Alipay does not expose a public personal-bill export API. The bill page
 * scheme is an app-owned compatibility entry point, so it is deliberately
 * kept in one place and always has a fallback to the Alipay home screen.
 * The user still completes the date range, email and payment verification in
 * Alipay; this app never handles a payment password.
 */
object AlipayBillExportLauncher {
    const val ALIPAY_PACKAGE = "com.eg.android.AlipayGphone"
    const val BILL_PAGE_APP_ID = "20000003"
    const val BILL_PAGE_URI = "alipays://platformapi/startapp?appId=$BILL_PAGE_APP_ID"
    const val LEGACY_BILL_PAGE_URI = "alipayqr://platformapi/startapp?saId=$BILL_PAGE_APP_ID"

    enum class Result {
        BILL_PAGE_OPENED,
        APP_OPENED,
        NOT_INSTALLED,
    }

    fun billPageIntent(): Intent = Intent(Intent.ACTION_VIEW, Uri.parse(BILL_PAGE_URI)).apply {
        setPackage(ALIPAY_PACKAGE)
    }

    fun legacyBillPageIntent(): Intent = Intent(Intent.ACTION_VIEW, Uri.parse(LEGACY_BILL_PAGE_URI)).apply {
        setPackage(ALIPAY_PACKAGE)
    }

    fun appIntent(): Intent = Intent(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_LAUNCHER)
        setPackage(ALIPAY_PACKAGE)
    }

    fun launch(context: Context): Result {
        return try {
            context.startActivity(withNewTaskIfNeeded(context, billPageIntent()))
            Result.BILL_PAGE_OPENED
        } catch (_: ActivityNotFoundException) {
            try {
                context.startActivity(withNewTaskIfNeeded(context, legacyBillPageIntent()))
                Result.BILL_PAGE_OPENED
            } catch (_: ActivityNotFoundException) {
                try {
                    context.startActivity(withNewTaskIfNeeded(context, appIntent()))
                    Result.APP_OPENED
                } catch (_: ActivityNotFoundException) {
                    Result.NOT_INSTALLED
                }
            }
        }
    }

    private fun withNewTaskIfNeeded(context: Context, intent: Intent): Intent = intent.apply {
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
