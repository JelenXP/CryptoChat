package com.jelenxp.cryptochat.crypto

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Rámcové (streamové) šifrování souborů AES-256-GCM. Na rozdíl od
 * [FileCryptoManager] (jeden blok v paměti) rozseká obsah na **rámce po
 * [FRAME_SIZE]** a šifruje/dešifruje proud přímo mezi vstupem a výstupem, takže
 * **paměť zůstává nízká i pro velké soubory** (drží se jen jeden rámec).
 *
 * Formát souboru:
 * ```
 * MAGIC(4) | VERSION(1) | baseNonce(8)
 * pak rámce: LENFIELD(4 BE) | ciphertext(len)          (LENFIELD nejvyšší bit = poslední rámec)
 * ```
 * Každý rámec je samostatná GCM operace:
 *  - nonce = baseNonce(8) || counter(4 BE)   (unikátní pro každý rámec i soubor),
 *  - AAD = counter(4 BE) || isLast(1)         (chrání pořadí a konec),
 *  - rámec 0 nese **metadata** (jméno + MIME přes [FileContainer]), rámce 1..N data.
 *
 * Bezpečnost proti manipulaci: poškození/záměna/přeházení rámce → GCM tag selže;
 * **useknutí** (zahození koncových rámců) → chybí rámec s příznakem „poslední" →
 * dešifrování skončí chybou. Nic se nevydá bez ověření.
 */
object FileStreamCipher {

    /** Velikost jednoho rámce (otevřený text). Malý = nízká paměť, zanedbatelná režie. */
    const val FRAME_SIZE = 1 * 1024 * 1024

    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    // Verze formátu. VERSION 2 nese PLNÝCH 96 bitů náhodného základu nonce
    // (12 B); starší VERSION 1 měla jen 64 bitů (8 B) + 32bitový čítač, takže
    // se napříč soubory téhož klíče opírala jen o 64bitovou náhodu. Čtení
    // VERSION 1 se zachovává, aby dřív zašifrované soubory šly pořád otevřít.
    private const val VERSION = 2
    private const val VERSION_LEGACY = 1
    private const val NONCE_LEN = 12
    private const val BASE_NONCE_LEN = 12            // VERSION 2
    private const val BASE_NONCE_LEN_LEGACY = 8      // VERSION 1
    private const val LAST_FLAG = 0x80000000.toInt() // nejvyšší bit LENFIELD = poslední rámec
    private const val LEN_MASK = 0x7FFFFFFF
    private val MAGIC = byteArrayOf('C'.code.toByte(), 'C'.code.toByte(), 'F'.code.toByte(), '1'.code.toByte())

    /** Metadata souboru získaná z [decrypt]. */
    data class Metadata(val name: String, val mime: String?)

    /**
     * Zašifruje proud [input] do [output]. Jméno a MIME se uloží jako první
     * (šifrovaný) rámec. [maxBytes] omezí velikost vstupu (překročení → výjimka).
     * [onProgress] dostává počet dosud přečtených bajtů vstupu.
     */
    fun encrypt(
        input: InputStream,
        output: OutputStream,
        key: SecretKey,
        name: String,
        mime: String?,
        maxBytes: Long,
        onProgress: (Long) -> Unit
    ) {
        val baseNonce = ByteArray(BASE_NONCE_LEN).also { SecureRandom().nextBytes(it) }
        output.write(MAGIC)
        output.write(VERSION)
        output.write(baseNonce)

        var counter = 0
        // Načteme první datový rámec dopředu, ať víme, jestli je rámec s metadaty
        // zároveň poslední (prázdný soubor).
        var chunk = readChunk(input)
        writeFrame(output, key, baseNonce, counter, isLast = (chunk == null), plain = FileContainer.pack(name, mime, ByteArray(0)))
        counter++

        var total = 0L
        while (chunk != null) {
            total += chunk.size
            if (total > maxBytes) throw IOException("Soubor překročil povolený limit.")
            onProgress(total)
            val next = readChunk(input)
            writeFrame(output, key, baseNonce, counter, isLast = (next == null), plain = chunk)
            counter++
            chunk = next
        }
        output.flush()
    }

    /**
     * Dešifruje proud [input] (formát z [encrypt]) do [output] a vrátí metadata.
     * [maxBytes] omezí velikost výstupu. [onProgress] dostává počet přečtených
     * bajtů vstupu. Poškození / špatný klíč / useknutí → výjimka.
     */
    fun decrypt(
        input: InputStream,
        output: OutputStream,
        key: SecretKey,
        maxBytes: Long,
        onProgress: (Long) -> Unit
    ): Metadata {
        val magic = ByteArray(4)
        readFully(input, magic)
        require(magic.contentEquals(MAGIC)) { "Není to zašifrovaný soubor CryptoChat." }
        val version = input.read()
        require(version == VERSION || version == VERSION_LEGACY) { "Nepodporovaná verze souboru." }
        val baseNonceLen = if (version == VERSION) BASE_NONCE_LEN else BASE_NONCE_LEN_LEGACY
        val baseNonce = ByteArray(baseNonceLen)
        readFully(input, baseNonce)

        var counter = 0
        var metadata: Metadata? = null
        var sawLast = false
        var outTotal = 0L
        var inTotal = (4 + 1 + baseNonceLen).toLong()

        while (true) {
            val lenField = readIntOrEof(input) ?: break // konec mezi rámci
            val isLast = (lenField and LAST_FLAG) != 0
            val len = lenField and LEN_MASK
            require(len in 1..(FRAME_SIZE + 64)) { "Poškozený rámec." }
            val ct = ByteArray(len)
            readFully(input, ct)
            inTotal += 4 + len

            val plain = decryptFrame(key, baseNonce, counter, isLast, ct)
            if (counter == 0) {
                val meta = FileContainer.unpack(plain)
                metadata = Metadata(meta.name, meta.mime)
            } else {
                outTotal += plain.size
                if (outTotal > maxBytes) throw IOException("Soubor překročil povolený limit.")
                output.write(plain)
            }
            onProgress(inTotal)
            counter++
            if (isLast) {
                sawLast = true
                break
            }
        }
        output.flush()
        require(sawLast) { "Soubor je neúplný (chybí konec)." }
        return metadata ?: throw IOException("Chybí metadata souboru.")
    }

    /** Začíná [header] magickými bajty tohoto formátu? (Rozliší šifrovaný soubor od legacy otevřeného.) */
    fun hasMagic(header: ByteArray): Boolean =
        header.size >= MAGIC.size && header.copyOf(MAGIC.size).contentEquals(MAGIC)

    /**
     * Dešifrující **čtecí** proud nad formátem z [encrypt] — na rozdíl od [decrypt]
     * (který tlačí do výstupu) se z něj dá číst postupně, takže jde přímo do
     * `BitmapFactory.decodeStream` nebo do posílání po kouscích a v paměti je jen
     * jeden rámec. Metadatový rámec 0 se přeskočí.
     *
     * Hlavička se ověří HNED (špatný magic/verze → [IOException] už tady). Poškozený
     * rámec, špatný klíč nebo useknutí (chybí rámec „poslední") se projeví jako
     * [IOException] při čtení — nikdy se nevydá neověřený bajt.
     */
    fun openDecrypting(input: InputStream, key: SecretKey): InputStream {
        val magic = ByteArray(4)
        readFully(input, magic)
        if (!magic.contentEquals(MAGIC)) throw IOException("Není to zašifrovaný soubor CryptoChat.")
        val version = input.read()
        if (version != VERSION && version != VERSION_LEGACY) throw IOException("Nepodporovaná verze souboru.")
        val baseNonce = ByteArray(if (version == VERSION) BASE_NONCE_LEN else BASE_NONCE_LEN_LEGACY)
        readFully(input, baseNonce)
        return FrameDecryptingStream(input, key, baseNonce)
    }

    private class FrameDecryptingStream(
        private val input: InputStream,
        private val key: SecretKey,
        private val baseNonce: ByteArray,
    ) : InputStream() {
        private var counter = 0
        private var sawLast = false
        private var buf = ByteArray(0)
        private var pos = 0

        /** Načte další datový rámec do [buf]; false = řádný konec (po rámci „poslední"). */
        private fun fill(): Boolean {
            while (pos >= buf.size) {
                if (sawLast) return false
                val lenField = readIntOrEof(input) ?: throw IOException("Soubor je neúplný (chybí konec).")
                val isLast = (lenField and LAST_FLAG) != 0
                val len = lenField and LEN_MASK
                if (len !in 1..(FRAME_SIZE + 64)) throw IOException("Poškozený rámec.")
                val ct = ByteArray(len)
                readFully(input, ct)
                val plain = try {
                    decryptFrame(key, baseNonce, counter, isLast, ct)
                } catch (e: java.security.GeneralSecurityException) {
                    throw IOException("Rámec neprošel ověřením.", e)
                }
                val isMeta = counter == 0
                counter++
                if (isLast) sawLast = true
                if (!isMeta) { buf = plain; pos = 0 }
            }
            return true
        }

        override fun read(): Int {
            if (!fill()) return -1
            return buf[pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val n = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        override fun available(): Int = buf.size - pos

        override fun close() = input.close()
    }

    // --- interní ---

    private fun writeFrame(
        output: OutputStream,
        key: SecretKey,
        baseNonce: ByteArray,
        counter: Int,
        isLast: Boolean,
        plain: ByteArray
    ) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce(baseNonce, counter)))
        cipher.updateAAD(aad(counter, isLast))
        val ct = cipher.doFinal(plain)
        var lenField = ct.size
        if (isLast) lenField = lenField or LAST_FLAG
        writeIntBE(output, lenField)
        output.write(ct)
    }

    private fun decryptFrame(
        key: SecretKey,
        baseNonce: ByteArray,
        counter: Int,
        isLast: Boolean,
        ct: ByteArray
    ): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce(baseNonce, counter)))
        cipher.updateAAD(aad(counter, isLast))
        return cipher.doFinal(ct)
    }

    /**
     * 12bajtový GCM nonce, unikátní pro každý rámec i soubor.
     *  - VERSION 2 (základ 12 B): čítač rámce XORován do posledních 4 bajtů
     *    plně náhodného 96bitového základu. Různý čítač → různý nonce v rámci
     *    souboru; kolize napříč soubory potřebuje srážku celého 96bitového
     *    základu (birthday ~2^48, nedosažitelné).
     *  - VERSION 1 (základ 8 B): historicky `baseNonce(8) || counter(4 BE)`.
     */
    private fun nonce(baseNonce: ByteArray, counter: Int): ByteArray {
        if (baseNonce.size == BASE_NONCE_LEN_LEGACY) return baseNonce + intToBytes(counter)
        val n = baseNonce.copyOf(NONCE_LEN)
        val c = intToBytes(counter)
        for (i in 0 until 4) {
            n[NONCE_LEN - 4 + i] = (n[NONCE_LEN - 4 + i].toInt() xor c[i].toInt()).toByte()
        }
        return n
    }

    private fun aad(counter: Int, isLast: Boolean): ByteArray =
        intToBytes(counter) + byteArrayOf(if (isLast) 1 else 0)

    /** Načte až [FRAME_SIZE] bajtů; vrátí přesně velké pole, nebo null na konci. */
    private fun readChunk(input: InputStream): ByteArray? {
        val buffer = ByteArray(FRAME_SIZE)
        var off = 0
        while (off < FRAME_SIZE) {
            val read = input.read(buffer, off, FRAME_SIZE - off)
            if (read < 0) break
            off += read
        }
        return when (off) {
            0 -> null
            FRAME_SIZE -> buffer
            else -> buffer.copyOf(off)
        }
    }

    private fun readFully(input: InputStream, dst: ByteArray) {
        var off = 0
        while (off < dst.size) {
            val read = input.read(dst, off, dst.size - off)
            if (read < 0) throw IOException("Neúplný soubor.")
            off += read
        }
    }

    /** Přečte 4bajtové BE číslo, nebo null když je hned konec proudu. */
    private fun readIntOrEof(input: InputStream): Int? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        val b2 = input.read()
        val b3 = input.read()
        if (b1 < 0 || b2 < 0 || b3 < 0) throw IOException("Neúplný rámec.")
        return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    private fun writeIntBE(output: OutputStream, value: Int) {
        output.write((value ushr 24) and 0xFF)
        output.write((value ushr 16) and 0xFF)
        output.write((value ushr 8) and 0xFF)
        output.write(value and 0xFF)
    }

    private fun intToBytes(value: Int): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte()
    )
}
