package com.relos.personalfinance

import android.app.Application
import android.os.Build
import androidx.work.Configuration
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.relos.personalfinance.sync.EmailSyncScheduler

class FinanceApplication : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    override fun onCreate() {
        super.onCreate()
        PDFBoxResourceLoader.init(this)
        if (!Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
            EmailSyncScheduler.schedule(this)
        }
    }
}
