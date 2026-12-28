package com.indo

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class SweetfoxPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(Sweetfox())
    }
}
