package com.tamimarafat.porthole.example

import android.content.Context
import androidx.core.content.edit

/** Remembers the example's own keep-running gateway command id per workspace key. */
internal class GatewayIds(
    context: Context,
) {
    private val prefs = context.getSharedPreferences("gateway-example", Context.MODE_PRIVATE)

    fun get(key: String): String? = prefs.getString(key, null)

    fun put(
        key: String,
        id: String,
    ) {
        prefs.edit { putString(key, id) }
    }

    fun remove(key: String) {
        prefs.edit { remove(key) }
    }
}
