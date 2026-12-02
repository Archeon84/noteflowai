package com.noteflowai.app.security

import android.content.Context
import android.content.Intent
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Authenticates app-internal PendingIntents targeting exported MainActivity
 * (widgets, notifications) so external apps or BROWSABLE intent:// URIs
 * cannot inject privileged extras like WIDGET_ACTION or navigate_to.
 */
object InternalIntentAuth {
    private const val PREFS_NAME = "internal_intent_auth"
    private const val KEY_TOKEN = "intent_token"
    const val EXTRA_INTERNAL_TOKEN = "com.noteflowai.app.INTERNAL_TOKEN"

    @Volatile
    private var cachedToken: String? = null

    private fun getOrCreateToken(context: Context): String {
        cachedToken?.let { return it }
        synchronized(this) {
            cachedToken?.let { return it }
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val existing = prefs.getString(KEY_TOKEN, null)
            val token = if (!existing.isNullOrBlank()) {
                existing
            } else {
                val bytes = ByteArray(32)
                SecureRandom().nextBytes(bytes)
                val generated = bytes.joinToString("") { "%02x".format(it) }
                prefs.edit().putString(KEY_TOKEN, generated).commit()
                generated
            }
            cachedToken = token
            return token
        }
    }

    fun authorize(context: Context, intent: Intent): Intent {
        intent.putExtra(EXTRA_INTERNAL_TOKEN, getOrCreateToken(context))
        return intent
    }

    fun isAuthorized(context: Context, intent: Intent?): Boolean {
        if (intent == null) return false
        val provided = intent.getStringExtra(EXTRA_INTERNAL_TOKEN) ?: return false
        val expected = getOrCreateToken(context)
        return MessageDigest.isEqual(
            provided.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
    }
}
