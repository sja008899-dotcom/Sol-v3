package com.example.sol.core

import android.content.Context

/** Plain SharedPreferences: no DataStore/Proto dependency for six values. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("sol_v3", Context.MODE_PRIVATE)

    var autoSpeak: Boolean
        get() = sp.getBoolean("auto_speak", true)
        set(v) = sp.edit().putBoolean("auto_speak", v).apply()

    /** 0.7 … 1.5, applied to Piper length scale. */
    var speechSpeed: Float
        get() = sp.getFloat("speech_speed", 1.0f)
        set(v) = sp.edit().putFloat("speech_speed", v.coerceIn(0.7f, 1.5f)).apply()

    var llmEnabled: Boolean
        get() = sp.getBoolean("llm_enabled", true)
        set(v) = sp.edit().putBoolean("llm_enabled", v).apply()

    /** Default Divar city slug (e.g. "tehran"); null = all of Iran. */
    var divarCity: String?
        get() = sp.getString("divar_city", null)
        set(v) = sp.edit().putString("divar_city", v).apply()

    /** Selected model id per kind ("asr", "tts", "llm"). */
    fun selected(kind: String): String? = sp.getString("sel_$kind", null)
    fun select(kind: String, id: String?) = sp.edit().putString("sel_$kind", id).apply()

    /** Pending reminders as a JSON array string (see [Reminders]). */
    var remindersJson: String
        get() = sp.getString("reminders", "[]") ?: "[]"
        set(v) = sp.edit().putString("reminders", v).apply()
}
