package com.cartoonanime

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CartoonAnimePlugin : Plugin() {
    override fun load(context: Context) {
        val diagnostics = CartoonAnimeDiagnosticSession("plugin_load")
        diagnostics.info(
            "registration_started",
            "application_package" to context.applicationContext.packageName,
        )
        try {
            registerMainAPI(CartoonAnime(context.applicationContext))
            diagnostics.info("registration_completed")
        } catch (error: Throwable) {
            diagnostics.exception("registration_failed", error)
            throw error
        }
    }
}
