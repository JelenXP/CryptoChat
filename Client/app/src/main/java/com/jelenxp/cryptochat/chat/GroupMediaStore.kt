package com.jelenxp.cryptochat.chat

import android.content.Context
import java.io.File
import java.security.SecureRandom

/**
 * Ukládání médií (fotek) skupinových zpráv na disk. Přijaté bajty se uloží jako
 * soubor a do historie jde jen cesta ([GroupChatMessage.mediaPath]). Komprese fotky
 * PŘED odesláním je věc volajícího (UI), stejně jako u 1:1 `ChatMediaStore` — tady
 * jde jen o bezztrátové uložení už hotových bajtů.
 */
object GroupMediaStore {

    private const val DIR = "group_media"

    /**
     * Uloží bajty fotky pro skupinu a vrátí absolutní cestu, nebo null při selhání.
     * Volající MUSÍ null brát jako selhání zápisu (jinak by se fotka po ACKnutí
     * ztratila — relay blob po vyzvednutí maže).
     */
    fun save(context: Context, groupId: String, bytes: ByteArray): String? {
        return try {
            val safe = groupId.filter { it.isLetterOrDigit() || it == '-' }.take(64).ifEmpty { "unknown" }
            val dir = File(File(context.applicationContext.filesDir, DIR), safe).apply { mkdirs() }
            val name = ByteArray(12).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it) } + ".bin"
            val file = File(dir, name)
            MediaVault.writeBytes(context, file, bytes) // at rest šifrovaně (A8)
            file.absolutePath
        } catch (_: Throwable) {
            null
        }
    }

    private fun dirFor(context: Context, groupId: String): File {
        val safe = groupId.filter { it.isLetterOrDigit() || it == '-' }.take(64).ifEmpty { "unknown" }
        return File(File(context.applicationContext.filesDir, DIR), safe).apply { mkdirs() }
    }

    /**
     * Jméno souboru od protějšku, bezpečné pro zobrazení i disk: bez řídicích znaků a
     * oddělovačů cest, nejvýš 120 znaků, nikdy prázdné.
     */
    fun safeDisplayName(name: String): String =
        name.filter { !it.isISOControl() && it != '/' && it != '\\' }.trim().take(120).ifBlank { "file" }

    /**
     * Nový (zatím neexistující) soubor ve složce skupiny: `<náhodné>_<jméno>` —
     * [ChatMediaStore.displayNameOf] pak při otevření vrátí původní jméno. Null při chybě.
     */
    fun newFile(context: Context, groupId: String, displayName: String): File? = try {
        val rnd = ByteArray(6).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val safe = safeDisplayName(displayName).map { if (it.isLetterOrDigit() || it == '.' || it == '-' || it == '_') it else '_' }
            .joinToString("").take(60)
        File(dirFor(context, groupId), "${rnd}_$safe")
    } catch (_: Throwable) {
        null
    }

    /** Zkopíruje vybraný soubor (šifrovaně, nejvýš [GroupSharedFile.MAX_BYTES]) do složky skupiny. */
    fun copyIn(context: Context, groupId: String, uri: android.net.Uri, displayName: String): String? {
        val out = newFile(context, groupId, displayName) ?: return null
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                MediaVault.write(context, out, input, GroupSharedFile.MAX_BYTES)
            } ?: return null
            out.absolutePath
        } catch (_: Throwable) {
            runCatching { out.delete() }
            null
        }
    }

    /** Smaže všechna média skupiny (při jejím opuštění/smazání). */
    fun clear(context: Context, groupId: String) {
        try {
            val safe = groupId.filter { it.isLetterOrDigit() || it == '-' }.take(64).ifEmpty { "unknown" }
            File(File(context.applicationContext.filesDir, DIR), safe).deleteRecursively()
        } catch (_: Throwable) {
        }
    }
}
