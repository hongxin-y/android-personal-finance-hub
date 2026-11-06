package com.relos.personalfinance

import android.app.Application
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.relos.personalfinance.sync.EmailSyncScheduler

class FinanceApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        PDFBoxResourceLoader.init(this)
        EmailSyncScheduler.schedule(this)
    }
}
