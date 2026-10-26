package com.relos.personalfinance

import android.app.Application
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader

class FinanceApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        PDFBoxResourceLoader.init(this)
    }
}
