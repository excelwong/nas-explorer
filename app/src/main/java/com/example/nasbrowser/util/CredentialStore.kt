package com.example.nasbrowser.util

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import org.json.JSONArray
import org.json.JSONObject

/** Login details for one LAN host, remembered only after a successful SMB session. */
data class LanCredential(
    val host: String,
    val username: String,
    val domain: String,
    val password: String
)

/**
 * Per-host SMB credentials, encrypted with the AndroidKeyStore-backed EncryptedSharedPreferences
 * (same protection as [PrefsStore], but independent of the single "current connection" record so
 * that bookmarking several NAS boxes does not make them fight over one password).
 */
object CredentialStore {
    private const val FILE = "nas_lan_credentials"
    private const val KEY = "items"

    fun list(ctx: Context): MutableList<LanCredential> {
        val raw = sp(ctx).getString(KEY, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<LanCredential>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    LanCredential(
                        o.optString("host"),
                        o.optString("username"),
                        o.optString("domain"),
                        o.optString("password")
                    )
                )
            }
            out
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    /** Most recently saved credential for [host], or null when this host was never logged in. */
    fun find(ctx: Context, host: String): LanCredential? =
        list(ctx).firstOrNull { it.host == host }

    fun save(ctx: Context, c: LanCredential) {
        if (c.host.isBlank()) return
        val items = list(ctx).filterNot { it.host == c.host }.toMutableList()
        items.add(0, c)
        persist(ctx, items)
    }

    fun clear(ctx: Context, host: String) {
        persist(ctx, list(ctx).filterNot { it.host == host })
    }

    private fun persist(ctx: Context, items: List<LanCredential>) {
        val arr = JSONArray()
        items.forEach {
            arr.put(
                JSONObject()
                    .put("host", it.host)
                    .put("username", it.username)
                    .put("domain", it.domain)
                    .put("password", it.password)
            )
        }
        sp(ctx).edit().putString(KEY, arr.toString()).apply()
    }

    private fun sp(ctx: Context): SharedPreferences = try {
        val alias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
        EncryptedSharedPreferences.create(
            FILE,
            alias,
            ctx,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (_: Exception) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }
}
