package com.jelenxp.cryptochat

import android.app.Application
import android.util.Log
import com.jelenxp.cryptochat.chat.TorController
import com.jelenxp.cryptochat.data.SettingsRepository
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Neošetřenou výjimku sice nejde "vyléčit" a appka i tak spadne (to je
 * v Androidu normální a záměrné chování), ale díky tomuto handleru se
 * poslední pád zapíše do souboru `crash_log.txt` v interním úložišti
 * aplikace. Jde ho pak vyčíst přes adb (`adb shell run-as
 * com.jelenxp.cryptochat cat files/crash_log.txt`) nebo souborovým
 * manažerem s root přístupem - užitečné pro diagnostiku i bez nutnosti mít
 * telefon připojený k počítači v okamžiku pádu.
 *
 * Skutečná ochrana proti pádům je v jednotlivých try/catch blocích v kódu
 * (ContactRepository, KeystoreCryptoHelper, AppLock) - tenhle handler je
 * jen "poslední záchranná síť" pro diagnostiku toho, co se případně nechytilo.
 */
class CryptoChatApplication : Application() {

    override fun onCreate() {
        super.onCreate()

        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val logFile = File(filesDir, "crash_log.txt")
                logFile.writeText("[$timestamp] Uncaught exception on thread ${thread.name}:\n$sw")
                Log.e("CryptoChatApp", "Uncaught exception, wrote crash_log.txt", throwable)
            } catch (loggingError: Exception) {
                // I logování pádu může teoreticky selhat (např. plný disk) -
                // v tom případě prostě pokračujeme na výchozí handler beze
                // změny, ať appka spadne standardním způsobem.
                Log.e("CryptoChatApp", "Failed to write crash log", loggingError)
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }

        // Předehřátí Toru: bootstrap zabudovaného Toru trvá desítky sekund a je
        // to nejpomalejší část cesty k prvnímu spojení. Když ho nastartujeme už
        // tady (se startem procesu), překryje se s nafouknutím UI místo aby na něj
        // čekal - appka je tak připravená přijímat/posílat znatelně dřív.
        //
        // POZOR na invariant: startuje se JEN samotný Tor proces
        // (TorController.ensureStarted = enqueue StartDaemon), NIKOLIV foreground
        // service. FGS (drží Tor teplý + zprávy na pozadí) se dál spouští až
        // z MainActivity.onStart / BootReceiver, kdy je appka v popředí - odtud ho
        // Android 12+ pustit smí (z Application.onCreate to hází
        // ForegroundServiceStartNotAllowedException). Tenhle zákaz se týká startu
        // SLUŽBY, ne tor procesu, takže předehřátí ho neporušuje.
        //
        // ensureStarted je idempotentní (@Synchronized, no-op když už runtime žije),
        // takže pozdější volání z FGS nic nezdvojí. Dělá diskovou IO (getDir +
        // stavba runtime + čtení SharedPreferences), proto na pozadí, ne na hlavním
        // vlákně. Gatováno na nastavený .onion relay - bez chatu Tor nestartujeme.
        val appContext = this
        Thread {
            try {
                if (SettingsRepository(appContext).getRelayUrl().contains(".onion")) {
                    TorController.ensureStarted(appContext)
                }
            } catch (t: Throwable) {
                // Předehřátí je čistě optimalizace - když selže, appka běží dál
                // a Tor se stejně nahodí z FGS při přechodu do popředí.
                Log.w("CryptoChatApp", "Predehrati Toru pri startu selhalo", t)
            }
        }.apply { isDaemon = true; name = "tor-prewarm" }.start()

        // Média chatu at rest (nález A8): zapamatuj kontext pro dekódování a na pozadí
        // přešifruj legacy otevřené fotky/soubory z doby před šifrováním. Idempotentní
        // (už šifrované přeskočí), takže běh při každém startu je levný.
        com.jelenxp.cryptochat.chat.MediaVault.init(this)
        Thread {
            try {
                com.jelenxp.cryptochat.chat.MediaVault.migrateLegacy(
                    appContext,
                    com.jelenxp.cryptochat.chat.MediaVault.MEDIA_DIRS.map { File(filesDir, it) }
                )
            } catch (t: Throwable) {
                Log.w("CryptoChatApp", "Migrace medii selhala", t)
            }
        }.apply { isDaemon = true; name = "media-migrate" }.start()
    }
}
