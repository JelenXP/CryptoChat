package com.jelenxp.cryptochat.chat

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Počítadlo nepřečtených zpráv SKUPIN (analogie 1:1 `ChatRepository.getUnreadCount`).
 * Zvyšuje ho služba při příjmu mimo otevřenou skupinu, nuluje otevření skupiny. Drží se
 * jen lokálně; v SharedPreferences leží jen náhodné id skupiny a číslo (žádný obsah).
 *
 * Ztlumení a koncepty skupin sdílí úložiště s 1:1 ([MuteStore], [DraftStore]) pod
 * klíčem [chatKey] - prefix vylučuje kolizi s id kontaktu (UUID).
 */
object GroupUnread {

    private const val PREFS = "crypto_chat_group_unread"
    private val lock = Any()

    private val _version = MutableStateFlow(0L)

    /** Mění se při každé změně počítadla - seznam konverzací podle něj hned překreslí odznak. */
    val version: StateFlow<Long> = _version

    /** Klíč skupiny ve sdílených úložištích (ztlumení, koncepty, notifikace). */
    fun chatKey(groupId: String): String = "group:$groupId"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(groupId: String) = "u_$groupId"

    fun get(context: Context, groupId: String): Int = try {
        prefs(context).getInt(key(groupId), 0)
    } catch (_: Exception) {
        0
    }

    /** Přičte [count] nepřečtených (atomicky, durabilně - volá poll smyčka na IO vlákně). */
    fun add(context: Context, groupId: String, count: Int) {
        if (count <= 0) return
        synchronized(lock) {
            try {
                prefs(context).edit().putInt(key(groupId), get(context, groupId) + count).commit()
                _version.value = _version.value + 1
            } catch (_: Exception) {
            }
        }
    }

    /** Skupina otevřená = přečteno. */
    fun markRead(context: Context, groupId: String) = synchronized(lock) {
        try {
            if (get(context, groupId) != 0) {
                prefs(context).edit().putInt(key(groupId), 0).apply()
                _version.value = _version.value + 1
            }
        } catch (_: Exception) {
        }
    }

    /** Úklid při opuštění/smazání skupiny. */
    fun clear(context: Context, groupId: String) = synchronized(lock) {
        try {
            prefs(context).edit().remove(key(groupId)).apply()
            _version.value = _version.value + 1
        } catch (_: Exception) {
        }
    }
}
