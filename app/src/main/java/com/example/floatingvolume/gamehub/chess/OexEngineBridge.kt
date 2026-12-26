package com.example.floatingvolume.gamehub.chess

import android.content.Context
import android.content.Intent

/**
 * Safe Open Exchange Protocol (OEX) chess engine discovery helper.
 * Strictly user-initiated, 0 extra permissions, zero GPLv3 engine bundled.
 */
object OexEngineBridge {
    private const val ACTION_OEX_ENGINE = "intent.action.chess.ENGINE"

    fun listInstalledEngineLabels(context: Context): List<String> {
        return runCatching {
            val pm = context.packageManager
            val intent = Intent(ACTION_OEX_ENGINE)
            pm.queryIntentServices(intent, 0).mapNotNull { info ->
                info.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() }
            }.distinct()
        }.getOrDefault(emptyList())
    }
}
