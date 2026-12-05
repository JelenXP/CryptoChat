package com.jelenxp.cryptochat.chat

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Sdílené přílohy ve skupině (fotky i soubory) — **nahrávají se JEN JEDNOU**, ať je
 * ve skupině kolik chce členů.
 *
 * Dřív šla fotka každému členovi zvlášť (N−1 kopií do N−1 schránek). Teď:
 *  1. odesílatel zašifruje obsah náhodným **klíčem souboru** (jen pro tuhle přílohu),
 *     rozdělí na kousky ([CHUNK_PLAIN]) a každý uloží do vlastní schránky s
 *     **náhodným** neuhodnutelným ID — jednou,
 *  2. členům rozešle jen malý **manifest** (tenhle formát) uvnitř běžné podepsané
 *     skupinové obálky ([GroupEnvelope.KIND_FILE]),
 *  3. členové kousky stáhnou BEZ potvrzení (relay je nesmaže, vyprší až TTL), takže
 *     totéž kousky přečtou všichni.
 *
 * Manifest (uvnitř šifry a podpisu obálky — insider ho nepodvrhne za jiného člena):
 * ```
 * [1B ver=1][1B media 0=fotka 1=soubor][32B klíč][8B velikost BE][1B počet kousků]
 * počet × ([24B ID schránky][32B SHA-256 blobu kousku])
 * [1B délka jména][jméno UTF-8][1B délka MIME][MIME ASCII]
 * ```
 * Kousek (blob ve schránce): `[12B IV][AES-256-GCM ciphertext+tag]`, AAD sváže index,
 * počet i velikost — relay nemůže kousky prohodit ani useknout. Otisk v manifestu
 * navíc vybere ten správný blob, kdyby relay do schránky přimíchal cizí.
 *
 * Čistá JVM logika (bez Androidu) — testuje se v `GroupSharedFileTest`.
 */
object GroupSharedFile {

    const val VERSION: Byte = 1
    const val MEDIA_IMAGE: Byte = 0
    const val MEDIA_FILE: Byte = 1

    /** Plaintext jednoho kousku — jako 1:1 `RelaySync.CHUNK_SIZE` (pod 2MB limitem relaye i s režií). */
    const val CHUNK_PLAIN = 1_800_000

    /** Strop velikosti přílohy (25 MB, jako 1:1 soubory). */
    const val MAX_BYTES: Long = ChatMediaStore.MAX_FILE_BYTES

    /** Nejvíc kousků, co může platný manifest mít (odvozeno z limitu, ne natvrdo). */
    val MAX_CHUNKS: Int = chunksFor(MAX_BYTES)

    const val KEY_BYTES = 32
    const val BOX_ID_BYTES = 24
    private const val HASH_BYTES = 32
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    internal const val MAX_NAME_BYTES = 200
    internal const val MAX_MIME_BYTES = 100

    private const val AAD_LABEL = "CryptoChat/group/file/v1"

    private val random = SecureRandom()
    private val urlEncoder = java.util.Base64.getUrlEncoder().withoutPadding()

    data class Chunk(val boxId: ByteArray, val sha256: ByteArray) {
        /** ID schránky na relayi (base64url, 32 znaků — projde serverovým regexem). */
        val mailboxId: String get() = urlEncoder.encodeToString(boxId)
        override fun equals(other: Any?) = other is Chunk && boxId.contentEquals(other.boxId) && sha256.contentEquals(other.sha256)
        override fun hashCode() = boxId.contentHashCode() * 31 + sha256.contentHashCode()
    }

    data class Manifest(
        val media: Byte,
        val key: ByteArray,
        val size: Long,
        val chunks: List<Chunk>,
        val name: String,
        val mime: String,
    ) {
        val isImage: Boolean get() = media == MEDIA_IMAGE
        override fun equals(other: Any?) = other is Manifest && media == other.media && key.contentEquals(other.key) &&
            size == other.size && chunks == other.chunks && name == other.name && mime == other.mime
        override fun hashCode() = key.contentHashCode()
    }

    /** Kolik kousků má příloha velikosti [size] (min. 1). */
    fun chunksFor(size: Long): Int = if (size <= 0) 1 else ((size + CHUNK_PLAIN - 1) / CHUNK_PLAIN).toInt()

    /** Plaintext délka kousku [index] přílohy velikosti [size]. */
    fun chunkPlainSize(size: Long, index: Int): Int {
        val n = chunksFor(size)
        return if (index < n - 1) CHUNK_PLAIN else (size - (n - 1).toLong() * CHUNK_PLAIN).toInt()
    }

    fun newKey(): ByteArray = ByteArray(KEY_BYTES).also { random.nextBytes(it) }
    fun newBoxId(): ByteArray = ByteArray(BOX_ID_BYTES).also { random.nextBytes(it) }

    fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

    private fun aad(index: Int, count: Int, size: Long) =
        "$AAD_LABEL|i=$index|n=$count|sz=$size".toByteArray(Charsets.US_ASCII)

    /** Zašifruje jeden kousek (čerstvý IV — klíč je per-soubor, ale kousků je víc). */
    fun encryptChunk(key: ByteArray, index: Int, count: Int, size: Long, plain: ByteArray): ByteArray {
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
        c.updateAAD(aad(index, count, size))
        return iv + c.doFinal(plain)
    }

    /**
     * Ověří otisk a dešifruje kousek. Null = cizí/poškozený blob nebo nesedí délka
     * (nikdy nevyhazuje — volající zkusí další blob ze schránky).
     */
    fun decryptChunk(m: Manifest, index: Int, blob: ByteArray): ByteArray? {
        if (index !in m.chunks.indices) return null
        if (!MessageDigest.isEqual(sha256(blob), m.chunks[index].sha256)) return null
        if (blob.size < IV_BYTES + TAG_BITS / 8) return null
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(m.key, "AES"), GCMParameterSpec(TAG_BITS, blob, 0, IV_BYTES))
            c.updateAAD(aad(index, m.chunks.size, m.size))
            val plain = c.doFinal(blob, IV_BYTES, blob.size - IV_BYTES)
            if (plain.size != chunkPlainSize(m.size, index)) null else plain
        } catch (_: Exception) {
            null
        }
    }

    /** Ořízne UTF-8 na nejvýš [max] bajtů bez rozseknutí znaku. */
    internal fun truncateUtf8(s: String, max: Int): ByteArray {
        var out = s.toByteArray(Charsets.UTF_8)
        if (out.size <= max) return out
        var end = s.length
        while (end > 0) {
            out = s.substring(0, end).toByteArray(Charsets.UTF_8)
            if (out.size <= max) return out
            end--
            // nerozsekni náhradní pár (emoji)
            if (end > 0 && Character.isHighSurrogate(s[end - 1])) end--
        }
        return ByteArray(0)
    }

    fun encode(m: Manifest): ByteArray {
        require(m.key.size == KEY_BYTES)
        require(m.chunks.size == chunksFor(m.size) && m.chunks.size <= MAX_CHUNKS)
        val name = truncateUtf8(m.name, MAX_NAME_BYTES)
        val mime = m.mime.filter { it.code in 0x21..0x7E }.take(MAX_MIME_BYTES).toByteArray(Charsets.US_ASCII)
        val buf = ByteBuffer.allocate(1 + 1 + KEY_BYTES + 8 + 1 + m.chunks.size * (BOX_ID_BYTES + HASH_BYTES) + 1 + name.size + 1 + mime.size)
        buf.put(VERSION).put(m.media).put(m.key).putLong(m.size).put(m.chunks.size.toByte())
        for (c in m.chunks) {
            require(c.boxId.size == BOX_ID_BYTES && c.sha256.size == HASH_BYTES)
            buf.put(c.boxId).put(c.sha256)
        }
        buf.put(name.size.toByte()).put(name).put(mime.size.toByte()).put(mime)
        return buf.array()
    }

    /**
     * Rozparsuje manifest od protějšku. Nepřátelský vstup → null (nikdy výjimka):
     * neznámá verze/druh, velikost mimo `1..MAX_BYTES`, počet kousků nesedí s
     * velikostí, useknutí. Bajty ZA koncem se tolerují (budoucí rozšíření).
     */
    fun decode(b: ByteArray): Manifest? = try {
        val buf = ByteBuffer.wrap(b)
        if (buf.get() != VERSION) null else {
            val media = buf.get()
            if (media != MEDIA_IMAGE && media != MEDIA_FILE) null else {
                val key = ByteArray(KEY_BYTES).also { buf.get(it) }
                val size = buf.long
                val count = buf.get().toInt() and 0xFF
                if (size !in 1..MAX_BYTES || count != chunksFor(size)) null else {
                    val chunks = (0 until count).map {
                        Chunk(ByteArray(BOX_ID_BYTES).also { a -> buf.get(a) }, ByteArray(HASH_BYTES).also { a -> buf.get(a) })
                    }
                    val name = ByteArray(buf.get().toInt() and 0xFF).also { buf.get(it) }
                    val mime = ByteArray(buf.get().toInt() and 0xFF).also { buf.get(it) }
                    Manifest(media, key, size, chunks, String(name, Charsets.UTF_8), String(mime, Charsets.US_ASCII))
                }
            }
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Rozseká a zašifruje přílohu. [read] dodá další blok plaintextu (přesně
     * `chunkPlainSize` bajtů, jinak výjimka), [put] uloží blob do schránky a vrátí
     * úspěch. Vrací hotový manifest, nebo null když některý zápis selhal (pak se
     * celá příloha posílá znovu s novým klíčem i schránkami — nic se nepoužije napůl).
     */
    fun upload(
        media: Byte, size: Long, name: String, mime: String,
        read: (Int) -> ByteArray,
        put: (mailboxId: String, blob: ByteArray) -> Boolean,
    ): Manifest? {
        require(size in 1..MAX_BYTES) { "Velikost přílohy mimo limit." }
        val key = newKey()
        val n = chunksFor(size)
        val chunks = ArrayList<Chunk>(n)
        for (i in 0 until n) {
            val plain = read(chunkPlainSize(size, i))
            require(plain.size == chunkPlainSize(size, i)) { "Krátké čtení přílohy." }
            val blob = encryptChunk(key, i, n, size, plain)
            val c = Chunk(newBoxId(), sha256(blob))
            if (!put(c.mailboxId, blob)) return null
            chunks.add(c)
        }
        return Manifest(media, key, size, chunks, name, mime)
    }
}
