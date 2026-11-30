package com.egydead

import android.content.Context

/** Clears cookie values written in older plugin versions; live clearance stays in WebView's jar. */
object EgyDeadPrefsEncoder {
    private const val PREFS_NAME = "egydead_cf_prefs"
    private const val KEY_COOKIES = "cf_cookies"
    private const val KEY_TS = "last_ts"

    fun clear() {
        val ctx = getContext() ?: return
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .remove(KEY_COOKIES)
            .remove(KEY_TS)
            .apply()
    }

    private fun getContext(): Context? {
        EgyDeadPrefs.appContext?.let { return it }
        return try {
            Class.forName("com.lagradost.cloudstream3.CloudStreamApp")
                .getMethod("getContext")
                .invoke(null) as? Context
        } catch (_: Throwable) {
            try {
                Class.forName("com.lagradost.cloudstream3.AcraApplication")
                    .getMethod("getApplicationContext")
                    .invoke(null) as? Context
            } catch (_: Throwable) {
                null
            }
        }
    }
}
