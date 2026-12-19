package com.bikemode.callassistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.util.Log

/** Answering, rejecting and naming normal (SIM) phone calls. */
object PhoneCalls {
    private const val TAG = "PhoneCalls"

    val PERMISSIONS = arrayOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.ANSWER_PHONE_CALLS,
    )

    fun hasPermissions(c: Context) =
        PERMISSIONS.all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun answer(c: Context): Boolean {
        if (c.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) return false
        return try {
            c.getSystemService(TelecomManager::class.java).acceptRingingCall()
            true
        } catch (e: Exception) {
            Log.w(TAG, "acceptRingingCall failed", e)
            false
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun reject(c: Context): Boolean {
        if (c.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) return false
        return try {
            c.getSystemService(TelecomManager::class.java).endCall()
        } catch (e: Exception) {
            Log.w(TAG, "endCall failed", e)
            false
        }
    }

    fun contactName(c: Context, number: String): String? {
        if (c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            c.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (e: Exception) {
            Log.w(TAG, "Contact lookup failed", e)
            null
        }
    }

    /** "9876543210" -> "9 8 7 6 5 4 3 2 1 0" so text-to-speech reads it digit by digit. */
    fun spokenDigits(number: String) = number.filter { it.isDigit() }.toCharArray().joinToString(" ")
}
