package com.bikemode.callassistant

import android.content.Context

/** Small wrapper around the app's saved settings. */
object Prefs {
    private const val FILE = "bike_mode_prefs"

    private fun sp(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun phoneEnabled(c: Context) = sp(c).getBoolean("phone", false)
    fun setPhoneEnabled(c: Context, v: Boolean) = sp(c).edit().putBoolean("phone", v).apply()

    fun whatsappEnabled(c: Context) = sp(c).getBoolean("whatsapp", false)
    fun setWhatsappEnabled(c: Context, v: Boolean) = sp(c).edit().putBoolean("whatsapp", v).apply()

    fun muteRing(c: Context) = sp(c).getBoolean("mute_ring", true)
    fun setMuteRing(c: Context, v: Boolean) = sp(c).edit().putBoolean("mute_ring", v).apply()

    fun contactsOnly(c: Context) = sp(c).getBoolean("contacts_only", false)
    fun setContactsOnly(c: Context, v: Boolean) = sp(c).edit().putBoolean("contacts_only", v).apply()

    fun autoOff(c: Context) = sp(c).getBoolean("auto_off", true)
    fun setAutoOff(c: Context, v: Boolean) = sp(c).edit().putBoolean("auto_off", v).apply()

    fun voiceEndCall(c: Context) = sp(c).getBoolean("voice_end_call", false)
    fun setVoiceEndCall(c: Context, v: Boolean) = sp(c).edit().putBoolean("voice_end_call", v).apply()
}
