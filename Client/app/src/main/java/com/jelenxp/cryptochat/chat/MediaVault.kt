package com.jelenxp.cryptochat.chat

import android.content.Context
import android.util.Log
import com.jelenxp.cryptochat.crypto.FileStreamCipher
import com.jelenxp.cryptochat.crypto.StorageCrypto
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Šifrování médií chatu **at rest** (nález A8): fotky a soubory v `files/chat_media/`
 * (i rozpracované kousky přenosu) leží zašifrované AES-256-GCM po rámcích
 * ([FileStreamCipher]) náhodným 32B klíčem zařízení. Ten je uložený v SharedPreferences
 * ZABALENÝ přes [StorageCrypto] (ostře = neexportovatelný klíč v Android Keystore), takže
 * root / forenzní obraz bez Keystore média nepřečte - stejný model hrozby jako text zpráv.
 *
 * Zpětná kompatibilita: soubor bez magických bajtů je **legacy otevřený** (z doby před
 * šifrováním) a čte se přímo; [migrateLegacy] je na pozadí přešifruje na místě (stejná
 * cesta, atomické přejmenování), takže záznamy v historii se nemění.
 *
 * Bezpečnostní pravidlo: když zabalený klíč EXISTUJE, ale nejde rozbalit (přechodná chyba
 * Keystore), NIKDY se nevytváří nový - přepsáním by se všechna média nenávratně ztratila.
 * Vrátí se `null` a média jsou dočasně „nedostupná".
 */
object MediaVault {

    private const val TAG = "MediaVault"
    private const val PREFS = "chat_media_vault"
    private const val KEY_PREF = "media_key_v1"
    private const val KEY_LEN = 32
    private const val TMP_SUFFIX = ".vtmp"
    private const val STALE_TMP_MS = 60 * 60 * 1000L

    /** Adresáře s médii (relativně k `filesDir`), které se šifrují a migrují (vč. profilových fotek). */
    val MEDIA_DIRS = listOf("chat_media", "media_tmp", "group_media", "avatars")

    /** Šev pro testy; `null` = stejné at-rest šifrování jako historie ([RelaySync.storageCrypto]). */
    @Volatile
    var storageCrypto: StorageCrypto? = null

    @Volatile
    private var cachedKey: SecretKey? = null

    @Volatile
    private var appContext: Context? = null

    private val lock = Any()

    /** Zapamatuje si aplikační kontext (pro dekódování bez kontextu v UI). Volá `CryptoChatApplication`. */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** Jen pro testy: zapomene klíč i kontext (každý Robolectric test má čisté prefs). */
    internal fun resetForTests() {
        cachedKey = null
        appContext = null
    }

    internal fun context(): Context? = appContext

    /**
     * Klíč médií; vytvoří ho jen tehdy, když ještě žádný uložený není. Při nečitelném
     * uloženém klíči vrací `null` (NEPŘEPISOVAT, viz docstring objektu).
     */
    fun key(context: Context): SecretKey? {
        cachedKey?.let { return it }
        if (appContext == null) appContext = context.applicationContext
        synchronized(lock) {
            cachedKey?.let { return it }
            val crypto = storageCrypto ?: RelaySync.storageCrypto
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val stored = prefs.getString(KEY_PREF, null)
            val raw: ByteArray = if (stored != null) {
                val plain = crypto.decrypt(stored) ?: run {
                    Log.e(TAG, "Klíč médií nejde rozbalit - média jsou dočasně nedostupná")
                    return null
                }
                runCatching { Base64.getDecoder().decode(plain) }.getOrNull()
                    ?.takeIf { it.size == KEY_LEN } ?: run {
                    Log.e(TAG, "Uložený klíč médií je poškozený")
                    return null
                }
            } else {
                val fresh = ByteArray(KEY_LEN).also { SecureRandom().nextBytes(it) }
                val wrapped = try {
                    crypto.encrypt(Base64.getEncoder().encodeToString(fresh))
                } catch (e: Throwable) {
                    Log.e(TAG, "Zabalení klíče médií selhalo (${e.javaClass.simpleName})")
                    return null
                }
                // commit (ne apply): soubor zašifrovaný klíčem, který se neuložil, by byl ztracený.
                if (!prefs.edit().putString(KEY_PREF, wrapped).commit()) return null
                fresh
            }
            return SecretKeySpec(raw, "AES").also { cachedKey = it }
        }
    }

    /** Je soubor v našem šifrovaném formátu? (Jinak legacy otevřený.) */
    fun isEncrypted(file: File): Boolean = try {
        val header = ByteArray(4)
        val n = FileInputStream(file).use { it.read(header) }
        n == 4 && FileStreamCipher.hasMagic(header)
    } catch (e: IOException) {
        false
    }

    /**
     * Otevře médium ke čtení (otevřený obsah). Šifrovaný → dešifrující proud, legacy →
     * přímo. `null` když soubor chybí nebo není klíč. Chyba ověření se projeví jako
     * [IOException] při čtení.
     */
    fun openRead(context: Context, file: File): InputStream? {
        if (!file.isFile) return null
        if (!isEncrypted(file)) return BufferedInputStream(FileInputStream(file))
        val key = key(context) ?: return null
        return try {
            FileStreamCipher.openDecrypting(BufferedInputStream(FileInputStream(file)), key)
        } catch (e: IOException) {
            Log.e(TAG, "Médium nejde otevřít (${e.javaClass.simpleName})")
            null
        }
    }

    /** Přečte celé médium (otevřený obsah), nebo `null`. Pro fotky a zálohu. */
    fun readBytes(context: Context, path: String): ByteArray? = try {
        openRead(context, File(path))?.use { it.readBytes() }
    } catch (e: IOException) {
        Log.e(TAG, "Čtení média selhalo (${e.javaClass.simpleName})")
        null
    }

    /** Velikost OTEVŘENÉHO obsahu (u šifrovaného se spočítá ověřeným dešifrováním). `-1` = nejde. */
    fun plainSize(context: Context, file: File): Long = try {
        openRead(context, file)?.use { input ->
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
            }
            total
        } ?: -1L
    } catch (e: IOException) {
        -1L
    }

    /**
     * Zašifrovaně zapíše [input] do [target]: přes dočasný soubor a atomické přejmenování,
     * takže se nikdy neobjeví napůl zapsaný soubor. Vyhazuje [IOException] (volající ji
     * převádí na svůj výsledek - repozitáře nesmí spadnout). Vrací počet otevřených bajtů.
     */
    fun write(context: Context, target: File, input: InputStream, maxBytes: Long = Long.MAX_VALUE): Long {
        val tmp = File(target.parentFile, target.name + TMP_SUFFIX)
        val total = encryptToTmp(context, tmp, input, maxBytes)
        commitTmp(tmp, target)
        return total
    }

    /** Zašifruje [input] do dočasného souboru [tmp]; při chybě ho smaže a vyhodí [IOException]. */
    private fun encryptToTmp(context: Context, tmp: File, input: InputStream, maxBytes: Long): Long {
        val key = key(context) ?: throw IOException("Klíč médií není k dispozici")
        tmp.parentFile?.mkdirs()
        var total = 0L
        try {
            tmp.outputStream().use { out ->
                FileStreamCipher.encrypt(input, out, key, "", null, maxBytes) { total = it }
                out.fd.sync()
            }
        } catch (e: Throwable) {
            tmp.delete()
            throw if (e is IOException) e else IOException(e)
        }
        return total
    }

    /** Atomicky nahradí [target] dočasným souborem [tmp]. */
    private fun commitTmp(tmp: File, target: File) {
        if (!tmp.renameTo(target)) {
            // Windows/některé FS nepřepíší cíl renameTo - zkus po smazání.
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw IOException("Přejmenování selhalo")
            }
        }
    }

    /** Zašifrovaně zapíše bajty. */
    fun writeBytes(context: Context, target: File, bytes: ByteArray) {
        write(context, target, bytes.inputStream())
    }

    /**
     * Přešifruje legacy otevřené soubory v [dirs] na místě. Bezpečné opakovat (už
     * šifrované přeskočí) a bezpečné přerušit (atomické přejmenování). Vrací počet
     * přešifrovaných. Volat mimo hlavní vlákno.
     */
    fun migrateLegacy(context: Context, dirs: List<File>): Int {
        if (key(context) == null) return 0
        var count = 0
        for (dir in dirs) {
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                if (f.name.endsWith(TMP_SUFFIX)) {
                    // Zbytek přerušeného zápisu - jen STARÝ, čerstvý může právě psát jiné vlákno.
                    if (System.currentTimeMillis() - f.lastModified() > STALE_TMP_MS) f.delete()
                    return@forEach
                }
                if (f.name == "meta" || f.name.endsWith(".json")) return@forEach
                if (isEncrypted(f)) return@forEach
                try {
                    // Zdroj se zavře PŘED přejmenováním (na některých FS nejde přepsat otevřený soubor).
                    val tmp = File(f.parentFile, f.name + TMP_SUFFIX)
                    FileInputStream(f).use { encryptToTmp(context, tmp, it, Long.MAX_VALUE) }
                    commitTmp(tmp, f)
                    count++
                } catch (e: IOException) {
                    Log.w(TAG, "Přešifrování média selhalo (${e.javaClass.simpleName}) - zkusí se příště")
                }
            }
        }
        if (count > 0) Log.i(TAG, "Přešifrováno $count legacy médií")
        return count
    }
}
