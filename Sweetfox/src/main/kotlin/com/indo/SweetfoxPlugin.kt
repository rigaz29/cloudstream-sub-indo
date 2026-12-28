package com.indo

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class SweetfoxPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Sweetfox(context.applicationContext))
    }
}
