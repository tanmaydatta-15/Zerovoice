package com.tanmaydatta.zerovoice

import android.app.Application
import com.google.android.material.color.DynamicColors

class ZeroVoiceApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
    }
}
