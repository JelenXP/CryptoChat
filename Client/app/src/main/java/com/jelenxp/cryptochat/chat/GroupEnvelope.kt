package com.jelenxp.cryptochat.chat

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Drátová obálka jedné SKUPINOVÉ zprávy (wire major 5). Leží na skupinových
 * schránkách (viz [GroupCrypto.inboxId]), které čtou jen členové skupiny, takže má
 * vlastní kind-space nezávislý na zmražených 1:1 `kind` z [ChatEnvelope].
 *
 * Blob:
 * ```
 * [1B major=5][8B senderMemberId][8B groupEpoch BE][4B msgNo BE][12B IV][GCM ciphertext+tag]
 *  \_______________ otevřená hlavička (čitelná před dešifrováním) _______________/
 * ```
 * Otevřená hlavička je **routing hint** — příjemce z ní pozná odesílatele a epochu,
 * aby zvolil správný sender-key řetěz. Sama je NEautentizovaná, ale je celá svázaná
 * v AAD, takže ji relay nemůže přehodit.
 *
 * Otevřený obsah (uvnitř šifry, chráněný GCM tagem), zarovnaný paddingem do košů:
 * ```
 * [1B kind][16B msgId][8B ts BE][4B dataLen BE][data][2B sigLen BE][Ed25519 podpis][ext trailer?][výplň 0]
 * ```
 * **`msgId`** je stabilní ID zprávy napříč zařízeními i resendy: dedup historie i
 * potvrzování doručenek je msgId-based (viz `GROUP_CHAT_PLAN.md` §1.8, v3.1-#1/#6).
 * Resend re-podepíše čerstvým `msgNo`, ale zachová `msgId`.
 *
 * **Ext trailer** (volitelný, ZA podpisem, TLV `[1B type][2B len BE][value]…`) nese
 * ozdoby běžné zprávy — dnes jen **odpověď** (typ 1 = 16 B cílový `msgId`). Leží tam,
 * kde dřív byla jen výplň, takže **starší parser ho nevidí** (čte přesně po podpis) a
 * zpětná kompatibilita drží — bez ext je blob bajt v bajt stejný jako dřív (golden).
 * Trailer je **zapečený v `sigData`**, tedy autentizovaný: insider ho nemůže přidat,
 * změnit ani strhnout, aniž by selhalo ověření podpisu. Neznámý TLV se přeskočí
 * (dopředná kompatibilita), poškozený se ignoruje — zpráva se kvůli ozdobě neztratí.
 *
 * **Podpis odesílatele** (Ed25519, [GroupIdentity]) je klíčová obrana: `GS` (a tedy
 * i `messageKey`) zná KAŽDÝ člen, takže GCM integrita NEchrání proti insiderovi —
 * ten umí dešifrovat i znovu-zašifrovat s platným tagem. Jediná obrana proti podvrhu
 * je podpis. Pokrývá `groupId | senderMemberId | epoch | msgNo | msgId | kind | ts |
 * data` (NE příjemce → společný pro všech N−1 kopií; příjemce sváže AAD).
 *
 * **Náhodný IV per blob** — nikdy odvozený z klíče (crypto#3): i když je sender-key
 * v epoše stabilní a N−1 kopií se liší jen recipient-AAD, čerstvý IV vylučuje
 * opakování (key, IV) = GCM forbidden attack.
 */
object GroupEnvelope {

    const val WIRE_MAJOR_GROUP = 5

    private const val IV_SIZE_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val GCM_TAG_BYTES = 16

    private const val SENDER_ID_BYTES = 8
    const val MSG_ID_BYTES = 16
    // major(1) + senderMemberId(8) + groupEpoch(8) + msgNo(4)
    private const val OPEN_HEADER = 1 + SENDER_ID_BYTES + 8 + 4
    // kind(1) + msgId(16) + ts(8) + dataLen(4)
    private const val INNER_HEADER = 1 + MSG_ID_BYTES + 8 + 4
    private const val SIG_LEN_FIELD = 2
    // Volitelný ext trailer ZA podpisem (v místě někdejší výplně). Délkový prefix +
    // TLV typ pro odpověď. Viz docstring — starší parser trailer nevidí (kompat).
    private const val EXT_LEN_FIELD = 2
    private const val EXT_TYPE_REPLY_TO: Byte = 1 // TLV: odpověď na cílový msgId (16 B)

    const val KIND_TEXT: Byte = 0
    const val KIND_IMAGE: Byte = 1

    /** Doručenka (delivery receipt): `data` = 16 B potvrzeného `msgId`. Řídicí, nejde do historie. */
    const val KIND_RECEIPT: Byte = 2

    /**
     * Reakce (emoji) na zprávu: `data` = `[16B cílový msgId][emoji UTF-8]`. Reagující =
     * odesílatel (z podepsané hlavičky). Prázdné emoji = ZRUŠENÍ reakce. Řídicí — mění
     * cílovou zprávu, nejde do historie jako nový řádek.
     */
    const val KIND_REACTION: Byte = 3

    /**
     * Úprava zprávy: `data` = `[16B cílový msgId][nový text UTF-8]`. Autor úpravy =
     * odesílatel; smí upravit jen VLASTNÍ zprávu (příjemce ověří odesílatele cíle).
     * Řídicí — přepíše text cílové zprávy, nejde do historie jako nový řádek.
     */
    const val KIND_EDIT: Byte = 4

    /**
     * Smazání zprávy pro všechny (náhrobek): `data` = `[16B cílový msgId]`. Odesílatel
     * smí smazat jen VLASTNÍ zprávu. Řídicí — z cílové zprávy udělá náhrobek.
     */
    const val KIND_DELETE: Byte = 5

    /**
     * Sdílená příloha (fotka/soubor): `data` = manifest [GroupSharedFile] (klíč souboru +
     * ID schránek s kousky). Obsah se nahrává JEN JEDNOU do sdílených schránek; po drátě
     * k členovi jde jen manifest. Jde do historie jako fotka/soubor. Stejný `msgId` s
     * novým manifestem = znovu nahraná příloha (po žádosti [KIND_FILE_REQUEST]).
     */
    const val KIND_FILE: Byte = 6

    /**
     * Žádost o znovu nahrání přílohy, jejíž kousky na relayi vypršely: `data` = 16 B
     * `msgId` přílohy. Posílá se jen jejímu autorovi. Řídicí — nejde do historie.
     */
    const val KIND_FILE_REQUEST: Byte = 7

    private const val LABEL_MSG = "CryptoChat/group/msg/v1"

    /** Rozbalený obsah skupinové zprávy. */
    sealed interface Opened {
        val timestamp: Long
        data class Text(override val timestamp: Long, val text: String) : Opened
        data class Image(override val timestamp: Long, val bytes: ByteArray) : Opened

        /** Doručenka: potvrzuje přijetí zprávy [ackedMsgIdHex]. Nejde do historie. */
        data class Receipt(override val timestamp: Long, val ackedMsgIdHex: String) : Opened

        /** Reakce na [targetMsgIdHex]; [emoji] prázdné = zrušení. Reagující = odesílatel. */
        data class Reaction(override val timestamp: Long, val targetMsgIdHex: String, val emoji: String) : Opened

        /** Úprava zprávy [targetMsgIdHex] na [newText]. Autor = odesílatel (jen vlastní zpráva). */
        data class Edit(override val timestamp: Long, val targetMsgIdHex: String, val newText: String) : Opened

        /** Smazání zprávy [targetMsgIdHex] pro všechny (náhrobek). Autor = odesílatel. */
        data class Delete(override val timestamp: Long, val targetMsgIdHex: String) : Opened

        /** Sdílená příloha: rozparsovaný [manifest] + jeho surové bajty ([raw], ukládají se do historie). */
        class File(override val timestamp: Long, val manifest: GroupSharedFile.Manifest, val raw: ByteArray) : Opened

        /** Žádost člena (odesílatele obálky) o znovu nahrání MÉ přílohy [targetMsgIdHex]. */
        data class FileRequest(override val timestamp: Long, val targetMsgIdHex: String) : Opened
    }

    /**
     * Výsledek [open]. `Ok` nese identitu odesílatele, `msgId` (dedup) a pozici pro
     * rouru; `Unreadable` = cizí klíč / poškození / neplatný podpis / neznámý kind →
     * karanténa a zkusit znovu (nikdy se nesmí tiše ztratit).
     */
    sealed interface Result {
        data class Ok(
            val senderMemberIdHex: String,
            val groupEpoch: Long,
            val msgNo: Int,
            val msgIdHex: String,
            val content: Opened,
            /** Cílový `msgId` (hex), na který tato zpráva odpovídá; null = není odpověď. */
            val replyToMsgIdHex: String? = null,
        ) : Result

        data object Unreadable : Result
    }

    /** Otevřená hlavička přečtená BEZ dešifrování (routing hint). */
    data class Header(
        val senderMemberIdHex: String,
        val groupEpoch: Long,
        val msgNo: Int,
        val ciphertextOffset: Int,
    )

    /**
     * Přečte otevřenou hlavičku (major, odesílatel, epocha, msgNo) bez dešifrování.
     * Vrací null, když blob nevypadá na major 5 nebo je useknutý.
     */
    fun readHeader(blob: ByteArray): Header? {
        if (blob.size < OPEN_HEADER + IV_SIZE_BYTES + GCM_TAG_BYTES) return null
        if ((blob[0].toInt() and 0xFF) != WIRE_MAJOR_GROUP) return null
        val sender = GroupCrypto.bytesToHex(blob.copyOfRange(1, 1 + SENDER_ID_BYTES))
        val buf = ByteBuffer.wrap(blob, 1 + SENDER_ID_BYTES, 12)
        val epoch = buf.long
        val msgNo = buf.int
        if (msgNo < 0) return null
        return Header(sender, epoch, msgNo, OPEN_HEADER)
    }

    /**
     * Zapečetí skupinovou zprávu. `messageKey` je per-zpráva klíč odesílatele
     * (z [GroupCrypto.senderStep]); `senderSignPrivateKeyBase64` je Ed25519 privát
     * odesílatele; `msgIdHex` je stabilní ID (16 B) generované jednou a zachované
     * i při resendu. Vrací hotový blob k zápisu do příchozí schránky příjemce.
     */
    fun seal(
        kind: Byte,
        data: ByteArray,
        timestamp: Long,
        msgNo: Int,
        msgIdHex: String,
        messageKey: ByteArray,
        senderSignPrivateKeyBase64: String,
        senderMemberIdHex: String,
        groupEpoch: Long,
        groupIdHex: String,
        recipientMemberIdHex: String,
        replyToMsgIdHex: String? = null,
    ): ByteArray {
        require(msgNo >= 0) { "msgNo nesmí být záporné." }
        val msgId = GroupCrypto.hexToBytes(msgIdHex)
        require(msgId.size == MSG_ID_BYTES) { "msgId musí mít $MSG_ID_BYTES B." }
        val openHeader = openHeaderBytes(senderMemberIdHex, groupEpoch, msgNo)

        // Ext trailer (dnes jen odpověď). Prázdný → žádný region → blob je bajt v bajt
        // stejný jako dřív (golden). Trailer se pečetí do podpisu (autentizovaný).
        val ext = replyToMsgIdHex?.let {
            val b = GroupCrypto.hexToBytes(it)
            require(b.size == MSG_ID_BYTES) { "replyTo msgId musí mít $MSG_ID_BYTES B." }
            encodeReplyExt(b)
        } ?: ByteArray(0)

        val sig = com.jelenxp.cryptochat.crypto.Base64Util.decode(
            GroupIdentity.sign(
                senderSignPrivateKeyBase64, LABEL_MSG,
                sigData(groupIdHex, senderMemberIdHex, groupEpoch, msgNo, msgId, kind, timestamp, data, ext)
            )
        )

        val extRegion = if (ext.isEmpty()) 0 else EXT_LEN_FIELD + ext.size
        val preLen = INNER_HEADER + data.size + SIG_LEN_FIELD + sig.size + extRegion
        // Jen fotka a doručenka jdou do MEDIA košů; textové a řídicí kindy (text, reakce)
        // do menších textových košů. Chování TEXT/IMAGE/RECEIPT se nemění (golden drží).
        val bucket = if (kind == KIND_IMAGE || kind == KIND_RECEIPT) ChatEnvelope.mediaBucketFor(preLen) else ChatEnvelope.bucketFor(preLen)
        val plaintext = ByteArray(bucket)
        plaintext[0] = kind
        System.arraycopy(msgId, 0, plaintext, 1, MSG_ID_BYTES)
        ByteBuffer.wrap(plaintext, 1 + MSG_ID_BYTES, 12).putLong(timestamp).putInt(data.size)
        System.arraycopy(data, 0, plaintext, INNER_HEADER, data.size)
        var pos = INNER_HEADER + data.size
        plaintext[pos] = ((sig.size ushr 8) and 0xFF).toByte()
        plaintext[pos + 1] = (sig.size and 0xFF).toByte()
        pos += SIG_LEN_FIELD
        System.arraycopy(sig, 0, plaintext, pos, sig.size)
        pos += sig.size
        if (ext.isNotEmpty()) {
            plaintext[pos] = ((ext.size ushr 8) and 0xFF).toByte()
            plaintext[pos + 1] = (ext.size and 0xFF).toByte()
            pos += EXT_LEN_FIELD
            System.arraycopy(ext, 0, plaintext, pos, ext.size)
        }
        // zbytek plaintextu už je 0 (výplň)

        val iv = ByteArray(IV_SIZE_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(messageKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad(groupIdHex, recipientMemberIdHex, openHeader))
        val ct = cipher.doFinal(plaintext)

        return openHeader + iv + ct
    }

    /**
     * Dešifruje a ověří skupinový blob. `messageKey` odvodí volající z pozice v
     * hlavičce; `senderSignPublicKeyBase64` MUSÍ volající dohledat **striktně podle
     * [Header.senderMemberIdHex]** z rosteru — jinak padá obrana proti impersonaci.
     * Ověří GCM (klíč, AAD = groupId+příjemce+hlavička) i podpis odesílatele; při
     * jakékoli neshodě vrací [Result.Unreadable].
     */
    fun open(
        blob: ByteArray,
        messageKey: ByteArray,
        senderSignPublicKeyBase64: String,
        groupIdHex: String,
        recipientMemberIdHex: String,
    ): Result {
        val header = readHeader(blob) ?: return Result.Unreadable
        val openHeader = blob.copyOfRange(0, header.ciphertextOffset)

        val plaintext = try {
            val iv = blob.copyOfRange(header.ciphertextOffset, header.ciphertextOffset + IV_SIZE_BYTES)
            val ct = blob.copyOfRange(header.ciphertextOffset + IV_SIZE_BYTES, blob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(messageKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad(groupIdHex, recipientMemberIdHex, openHeader))
            cipher.doFinal(ct)
        } catch (_: Exception) {
            return Result.Unreadable
        }

        return try {
            parse(plaintext, header, senderSignPublicKeyBase64, groupIdHex)
        } catch (_: Exception) {
            Result.Unreadable
        }
    }

    private fun parse(
        plaintext: ByteArray,
        header: Header,
        senderSignPublicKeyBase64: String,
        groupIdHex: String,
    ): Result {
        if (plaintext.size < INNER_HEADER) return Result.Unreadable
        val kind = plaintext[0]
        val msgId = plaintext.copyOfRange(1, 1 + MSG_ID_BYTES)
        val buf = ByteBuffer.wrap(plaintext, 1 + MSG_ID_BYTES, 12)
        val timestamp = buf.long
        val dataLen = buf.int
        // Odečítat, ne přičítat — INNER_HEADER + dataLen by u obřího dataLen přeteklo.
        if (dataLen < 0 || dataLen > plaintext.size - INNER_HEADER - SIG_LEN_FIELD) return Result.Unreadable
        val data = plaintext.copyOfRange(INNER_HEADER, INNER_HEADER + dataLen)

        var pos = INNER_HEADER + dataLen
        if (pos + SIG_LEN_FIELD > plaintext.size) return Result.Unreadable
        val sigLen = ((plaintext[pos].toInt() and 0xFF) shl 8) or (plaintext[pos + 1].toInt() and 0xFF)
        pos += SIG_LEN_FIELD
        if (pos + sigLen > plaintext.size) return Result.Unreadable
        val sig = plaintext.copyOfRange(pos, pos + sigLen)

        // Ext trailer ZA podpisem (v místě někdejší výplně). Prázdný / nulová výplň
        // (starší zpráva) → extLen = 0 → ext prázdný → sigData identický jako dřív.
        val extStart = pos + sigLen
        var ext = ByteArray(0)
        if (extStart + EXT_LEN_FIELD <= plaintext.size) {
            val extLen = ((plaintext[extStart].toInt() and 0xFF) shl 8) or (plaintext[extStart + 1].toInt() and 0xFF)
            if (extLen in 1..(plaintext.size - extStart - EXT_LEN_FIELD)) {
                ext = plaintext.copyOfRange(extStart + EXT_LEN_FIELD, extStart + EXT_LEN_FIELD + extLen)
            }
        }

        // Ověř podpis odesílatele nad autentizovaným kontextem (anti-impersonation).
        // Ext je součástí podpisu → strhnutí/podvržení odpovědi shodí ověření.
        val ok = GroupIdentity.verify(
            senderSignPublicKeyBase64, LABEL_MSG,
            sigData(groupIdHex, header.senderMemberIdHex, header.groupEpoch, header.msgNo, msgId, kind, timestamp, data, ext),
            com.jelenxp.cryptochat.crypto.Base64Util.encode(sig)
        )
        if (!ok) return Result.Unreadable

        val content = when (kind) {
            KIND_TEXT -> Opened.Text(timestamp, String(data, Charsets.UTF_8))
            KIND_IMAGE -> Opened.Image(timestamp, data)
            KIND_RECEIPT -> {
                if (data.size != MSG_ID_BYTES) return Result.Unreadable
                Opened.Receipt(timestamp, GroupCrypto.bytesToHex(data))
            }
            KIND_REACTION -> {
                if (data.size < MSG_ID_BYTES) return Result.Unreadable
                val target = GroupCrypto.bytesToHex(data.copyOfRange(0, MSG_ID_BYTES))
                val emoji = String(data, MSG_ID_BYTES, data.size - MSG_ID_BYTES, Charsets.UTF_8)
                Opened.Reaction(timestamp, target, emoji)
            }
            KIND_EDIT -> {
                if (data.size < MSG_ID_BYTES) return Result.Unreadable
                val target = GroupCrypto.bytesToHex(data.copyOfRange(0, MSG_ID_BYTES))
                val newText = String(data, MSG_ID_BYTES, data.size - MSG_ID_BYTES, Charsets.UTF_8)
                Opened.Edit(timestamp, target, newText)
            }
            KIND_DELETE -> {
                if (data.size != MSG_ID_BYTES) return Result.Unreadable
                Opened.Delete(timestamp, GroupCrypto.bytesToHex(data))
            }
            KIND_FILE -> {
                val m = GroupSharedFile.decode(data) ?: return Result.Unreadable
                Opened.File(timestamp, m, data)
            }
            KIND_FILE_REQUEST -> {
                if (data.size != MSG_ID_BYTES) return Result.Unreadable
                Opened.FileRequest(timestamp, GroupCrypto.bytesToHex(data))
            }
            else -> return Result.Unreadable // neznámý kind → karanténa
        }
        return Result.Ok(
            header.senderMemberIdHex, header.groupEpoch, header.msgNo,
            GroupCrypto.bytesToHex(msgId), content, parseReplyToFromExt(ext),
        )
    }

    private fun openHeaderBytes(senderMemberIdHex: String, groupEpoch: Long, msgNo: Int): ByteArray {
        val sender = GroupCrypto.hexToBytes(senderMemberIdHex)
        require(sender.size == SENDER_ID_BYTES) { "senderMemberId musí mít $SENDER_ID_BYTES B." }
        val out = ByteArray(OPEN_HEADER)
        out[0] = WIRE_MAJOR_GROUP.toByte()
        System.arraycopy(sender, 0, out, 1, SENDER_ID_BYTES)
        ByteBuffer.wrap(out, 1 + SENDER_ID_BYTES, 12).putLong(groupEpoch).putInt(msgNo)
        return out
    }

    /**
     * AAD: doménový štítek + groupId + PŘÍJEMCE + major + celá otevřená hlavička.
     * Sváže blob se schránkou příjemce (relay ho nepřehodí jinam) i s odesílatelem/
     * epochou/msgNo (nejde přepsat otevřenou hlavičku bez rozbití GCM tagu).
     */
    private fun aad(groupIdHex: String, recipientMemberIdHex: String, openHeader: ByteArray): ByteArray =
        "ccg|g=$groupIdHex|to=$recipientMemberIdHex|w=$WIRE_MAJOR_GROUP".toByteArray(Charsets.US_ASCII) + openHeader

    /**
     * Autentizovaný kontext pro podpis odesílatele (bez příjemce → společný pro všechny
     * kopie). `ext` je trailer za daty (prázdný u zpráv bez ozdoby) — zapečením do podpisu
     * je odpověď chráněná proti podvržení/strhnutí insiderem.
     *
     * **Svázání hranice data|ext (audit 2026-08-03-groups-1, kritická):** `data` i `ext`
     * jsou proměnné délky a spojují se bez oddělovače; `dataLen` je v šifře, ale NEbyl v
     * podpisu. Insider (zná klíč) tak mohl POSUNOUT hranici — zkrátit `data` a zbytek dát
     * do `ext` — a znovupoužít podpis oběti (zobrazil by zkrácený text jako od ní, zrušil
     * reakci, udělal edit-na-prázdno). Obrana: při NEPRÁZDNÉM ext se do podpisu přidají
     * DÉLKY `data` a `ext`. Útok vždy vyrobí neprázdný ext → spustí délkový tvar → nesedí
     * s původním podpisem. PRÁZDNÝ ext se podepisuje jako dřív, takže golden i zprávy bez
     * ozdoby drží beze změny (a re-split zprávy bez ozdoby vyrobí ext → délkový tvar → padá).
     */
    private fun sigData(
        groupIdHex: String,
        senderMemberIdHex: String,
        groupEpoch: Long,
        msgNo: Int,
        msgId: ByteArray,
        kind: Byte,
        timestamp: Long,
        data: ByteArray,
        ext: ByteArray,
    ): ByteArray {
        val gid = GroupCrypto.hexToBytes(groupIdHex)
        val sid = GroupCrypto.hexToBytes(senderMemberIdHex)
        return if (ext.isEmpty()) {
            val fixed = ByteArray(8 + 4 + MSG_ID_BYTES + 1 + 8) // epoch + msgNo + msgId + kind + ts
            ByteBuffer.wrap(fixed).putLong(groupEpoch).putInt(msgNo).put(msgId).put(kind).putLong(timestamp)
            gid + sid + fixed + data
        } else {
            val fixed = ByteArray(8 + 4 + MSG_ID_BYTES + 1 + 8 + 4 + 4) // … + dataLen + extLen
            ByteBuffer.wrap(fixed).putLong(groupEpoch).putInt(msgNo).put(msgId).put(kind).putLong(timestamp)
                .putInt(data.size).putInt(ext.size)
            gid + sid + fixed + data + ext
        }
    }

    /** Sestaví ext trailer s jedním TLV REPLY_TO (16 B cílový msgId). */
    internal fun encodeReplyExt(replyToMsgId: ByteArray): ByteArray {
        require(replyToMsgId.size == MSG_ID_BYTES) { "replyTo msgId musí mít $MSG_ID_BYTES B." }
        return byteArrayOf(EXT_TYPE_REPLY_TO, 0, MSG_ID_BYTES.toByte()) + replyToMsgId
    }

    /**
     * Vytáhne cíl odpovědi z ext traileru (TLV `[1B type][2B len BE][value]…`). Neznámé
     * typy přeskočí (dopředná kompatibilita); poškozený/useknutý trailer ignoruje (null) —
     * zpráva se kvůli ozdobě nikdy neztratí. Trailer je uvnitř podpisu = autentizovaný.
     */
    internal fun parseReplyToFromExt(ext: ByteArray): String? {
        var i = 0
        while (i + 1 + EXT_LEN_FIELD <= ext.size) {
            val type = ext[i]
            val len = ((ext[i + 1].toInt() and 0xFF) shl 8) or (ext[i + 2].toInt() and 0xFF)
            val vStart = i + 1 + EXT_LEN_FIELD
            if (vStart + len > ext.size) return null // useknuté → ignoruj zbytek
            if (type == EXT_TYPE_REPLY_TO && len == MSG_ID_BYTES) {
                return GroupCrypto.bytesToHex(ext.copyOfRange(vStart, vStart + len))
            }
            i = vStart + len
        }
        return null
    }
}
