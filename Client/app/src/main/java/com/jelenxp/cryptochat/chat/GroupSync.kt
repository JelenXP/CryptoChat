package com.jelenxp.cryptochat.chat

import android.content.Context
import com.jelenxp.cryptochat.crypto.KeystoreStorageCrypto
import com.jelenxp.cryptochat.crypto.StorageCrypto
import com.jelenxp.cryptochat.data.SettingsRepository

/**
 * Odesílací a přijímací roura skupinových zpráv — analogie 1:1 [RelaySync], ale
 * pro skupinový model (sdílený `GS`, fan-out do per-příjemce schránek, podepsané
 * doručenky). Testovatelná: [transport] a [storageCrypto] se v testech přepnou na
 * `FakeRelay` / `FakeStorageCrypto`, jinak se NEMĚNÍ.
 *
 * **Invariant (jako u 1:1):** schránka se ACKne (relay smaže) AŽ když je KAŽDÝ blob
 * dávky durabilně zpracovaný (uložen do historie, nebo do karantény). Když jediný
 * zápis selže, dávka se NEACKuje a relay bloby podrží — příště se zkusí znovu. Co
 * relay smazal, MUSÍ být v historii nebo v karanténě.
 *
 * **Rozsah fáze 4:** text + doručenky + fotky (příjem). Řídicí cesty (roster gossip,
 * rotace GS, resync) přijdou ve fázi 5 — zprávy cizí epochy / neznámého odesílatele
 * se zatím jen odloží do karantény (retry), nikdy nezahodí.
 */
object GroupSync {

    var transport: RelayTransport = RealRelayTransport
    var storageCrypto: StorageCrypto = KeystoreStorageCrypto

    private const val DAY_MS = 86_400_000L

    /**
     * Horní mez `msgNo` z otevřené (NEautentizované) hlavičky. `messageKeyAt` je
     * O(msgNo) HKDF a `msgNo` řídí relay/insider PŘED ověřením — bez stropu by blob
     * s `msgNo ≈ 2^31` zamrazil poll (miliardy HKDF). Analogie 1:1 `DoubleRatchet.SKIP_MAX`.
     * Strop je velkorysý strop reálného provozu na epochu (zprávy + doručenky); nad
     * něj = útok/junk → zahodit bez derivace. (Nález auditu fáze 4 #1 — kritická.)
     */
    private const val MAX_RECV_MSG_NO = 100_000

    /** Strop velikosti OBSAHU odchozí zprávy (pod per-blob limitem relaye ~2 MB). */
    private const val MAX_CONTENT_BYTES = 1_900_000

    /**
     * Nejmladší věk odchozí zprávy, kterou smí [flushOutbox] přeposlat. Chrání před
     * závodem s právě probíhajícím odesláním z UI (to má vlastní `pendingRecipients`,
     * dokud nedorazí doručenky) — flush se ho nechytí, dokud není zjevně uvázlá.
     */
    private const val RESEND_MIN_AGE_MS = 90_000L

    /**
     * Nejstarší zpráva, kterou [flushOutbox] ještě přepošle. Po tomhle stropu resend
     * skončí (zpráva zůstane „nepotvrzená" v UI) — jinak by trvale offline příjemce
     * nutil resend do nekonečna a pomalu vyčerpal `msgNo` epochy (nález v3.2 #3). Design:
     * doručenky jsou RECOVERY, ne detekce cenzora — resend má strop.
     */
    private const val RESEND_MAX_AGE_MS = 24L * 60 * 60 * 1000

    data class SendResult(val msgIdHex: String, val sent: Int, val failed: Int)

    /**
     * [reachable] = server aspoň jednou ODPOVĚDĚL (get neselhal), i když pak selhal
     * ZÁPIS do historie. Volající tak nesmíchá plný disk (server v pořádku) s
     * nedostupným serverem — jako 1:1 [RelaySync] (nález v3.2 A3).
     */
    data class PollResult(val received: Int, val failed: Int, val reachable: Boolean = false)

    /**
     * Kdy se která zpráva (`groupId:msgId`) naposledy automaticky přeposílala — rozestupy
     * resendů ([GroupSendLogic.resendDue]). Jen v paměti: po restartu procesu se nanejvýš
     * jednou přepošle navíc, což je levnější než další perzistence.
     */
    private val lastResendAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Jen pro testy. */
    internal fun resetResendStateForTests() = lastResendAt.clear()

    /** Per-skupina: den, pro který se naposledy kontrolovala VČEREJŠÍ schránka (gate baterie). */
    private val lastPrevInboxCheck = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Prvních 15 min po přelomu dne se včerejší schránka kontroluje pořád (překryv epoch). */
    private const val PREV_INBOX_GRACE_MS = 15L * 60 * 1000

    /** Jen pro testy: zahodí gate stav včerejší schránky. */
    internal fun resetPrevInboxStateForTests() = lastPrevInboxCheck.clear()

    fun dayEpoch(nowMs: Long): Long = nowMs / DAY_MS

    private fun repo(context: Context) = GroupChatRepository(context, storageCrypto)

    /**
     * Nejčerstvější uložený stav skupiny (roster, epocha), nebo předaný snímek, když
     * v úložišti není / nejde přečíst. Odesílání NESMÍ věřit snímku volajícího: UI drží
     * skupinu z doby otevření obrazovky, a když se mezitím někdo připojil, zpráva se
     * poslala „nikomu" a označila jako SENT — nováček ji nikdy nedostal (audit skupin, chyba 1).
     */
    internal fun fresh(context: Context, group: Group): Group =
        runCatching { GroupStore(context, storageCrypto).getGroup(group.groupId) }.getOrNull() ?: group

    // --- odesílání ---

    fun sendText(context: Context, group: Group, text: String, baseUrl: String, nowMs: Long, replyToMsgIdHex: String? = null): SendResult =
        send(context, group, GroupEnvelope.KIND_TEXT, text.toByteArray(Charsets.UTF_8), text, null, GroupChatMessage.Kind.TEXT, baseUrl, nowMs, replyToMsgIdHex)

    /**
     * Fotka jako SDÍLENÁ příloha ([GroupSharedFile]): nahraje se jednou, členům jde jen
     * manifest. [mediaPath] = už uložená (at rest šifrovaná) kopie; null = uložení selhalo.
     */
    fun sendImage(context: Context, group: Group, bytes: ByteArray, mediaPath: String?, baseUrl: String, nowMs: Long, replyToMsgIdHex: String? = null): SendResult =
        sendShared(context, group, GroupChatMessage.Kind.IMAGE, "", mediaPath, "image/jpeg", bytes.size.toLong(), baseUrl, nowMs, replyToMsgIdHex)

    /**
     * Soubor (dokument, video…) jako sdílená příloha. Zkopíruje ho k sobě (šifrovaně),
     * nahraje jednou a členům rozešle manifest. Null = nejde přečíst / nad [GroupSharedFile.MAX_BYTES].
     */
    fun sendFile(context: Context, group: Group, uri: android.net.Uri, baseUrl: String, nowMs: Long, replyToMsgIdHex: String? = null): SendResult? {
        val info = ChatMediaStore.fileInfo(context, uri) ?: return null
        if (info.size > GroupSharedFile.MAX_BYTES) return null
        val path = GroupMediaStore.copyIn(context, group.groupId, uri, info.name) ?: return null
        val size = MediaVault.plainSize(context, java.io.File(path))
        if (size !in 1..GroupSharedFile.MAX_BYTES) {
            runCatching { java.io.File(path).delete() }
            return null
        }
        return sendShared(context, group, GroupChatMessage.Kind.FILE, GroupMediaStore.safeDisplayName(info.name), path, info.mimeType, size, baseUrl, nowMs, replyToMsgIdHex)
    }

    /**
     * Jak dlouho se smí znovu použít poslední nahrání přílohy (kousky žijí na relayi 24 h
     * od zápisu). Rezerva 4 h, ať má příjemce čas stáhnout, než kousky vyprší.
     */
    internal const val REUSE_UPLOAD_MS = 20L * 60 * 60 * 1000

    /**
     * Na ŽÁDOST o znovu nahrání se poslední nahrání použije jen když je čerstvé — žádost
     * znamená, že kousky u žadatele chyběly (vypršely / relay restartoval). Zároveň
     * strop: insider nevynutí víc než jedno nahrání za tuhle dobu.
     */
    internal const val REQUEST_REUSE_MS = 10L * 60 * 1000

    private val uploadLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    internal fun sendShared(
        context: Context, group: Group, chatKind: GroupChatMessage.Kind, text: String,
        mediaPath: String?, mime: String, size: Long, baseUrl: String, nowMs: Long, replyToMsgIdHex: String?,
    ): SendResult {
        val group = fresh(context, group)
        if (group.isEnded) return SendResult("", 0, 0)
        val msgId = GroupCrypto.randomMsgId()
        val recipients = group.otherMembers().map { it.memberIdHex }
        val ref = GroupFileRef(mime = mime, size = size, state = GroupFileRef.State.DONE)
        if (mediaPath == null || size !in 1..GroupSharedFile.MAX_BYTES) {
            repo(context).appendIfAbsent(
                group.groupId,
                GroupChatMessage(msgId, null, text, nowMs, GroupChatMessage.Status.FAILED, chatKind, mediaPath, replyToMsgIdHex = replyToMsgIdHex, file = ref)
            )
            return SendResult(msgId, 0, recipients.size)
        }
        if (repo(context).appendIfAbsent(
                group.groupId,
                GroupChatMessage(msgId, null, text, nowMs, GroupChatMessage.Status.SENDING, chatKind, mediaPath, recipients.toSet(), replyToMsgIdHex = replyToMsgIdHex, recipients = recipients.toSet(), file = ref)
            ) == GroupChatRepository.AppendResult.FAILED
        ) return SendResult(msgId, 0, recipients.size)
        // Solo skupina: nikomu nic nenahrávej (nikdo by si kousky nestáhl).
        if (recipients.isEmpty()) {
            repo(context).setStatus(group.groupId, msgId, GroupChatMessage.Status.SENT)
            return SendResult(msgId, 0, 0)
        }
        val manifest = ensureUploaded(context, group.groupId, msgId, baseUrl, nowMs, REUSE_UPLOAD_MS)
        if (manifest == null) {
            repo(context).setStatus(group.groupId, msgId, GroupChatMessage.Status.FAILED)
            return SendResult(msgId, 0, recipients.size)
        }
        val ok = fanout(context, group, GroupEnvelope.KIND_FILE, manifest, msgId, nowMs, recipients, replyToMsgIdHex, baseUrl, nowMs)
        val sent = ok.size
        val status = GroupSendLogic.statusAfterFanout(sent, recipients.size - sent)
        if (status != GroupChatMessage.Status.SENDING) repo(context).setStatus(group.groupId, msgId, status)
        return SendResult(msgId, sent, recipients.size - sent)
    }

    /**
     * Vrátí manifest MOJÍ přílohy [msgIdHex] — poslední nahrání, je-li mladší než
     * [maxAgeMs], jinak ji nahraje znovu (nový klíč i schránky) a manifest uloží.
     * Null = nejde (zpráva zmizela/smazána, soubor chybí, zápis na relay selhal).
     * Per-zpráva zámek: UI retry a flushOutbox nesmí nahrávat totéž dvakrát naráz.
     */
    internal fun ensureUploaded(context: Context, groupId: String, msgIdHex: String, baseUrl: String, nowMs: Long, maxAgeMs: Long): ByteArray? =
        synchronized(uploadLocks.getOrPut("$groupId:$msgIdHex") { Any() }) {
            val r = repo(context)
            val msg = r.getMessages(groupId).firstOrNull { it.outgoing && it.msgIdHex == msgIdHex } ?: return null
            if (msg.deleted) return null
            val ref = msg.file ?: return null
            ref.manifestB64?.let { b64 ->
                if (nowMs - ref.at in 0 until maxAgeMs) return runCatching { java.util.Base64.getDecoder().decode(b64) }.getOrNull()
            }
            val path = msg.mediaPath ?: return null
            val file = java.io.File(path)
            val size = MediaVault.plainSize(context, file)
            if (size !in 1..GroupSharedFile.MAX_BYTES) return null
            val media = if (msg.kind == GroupChatMessage.Kind.IMAGE) GroupSharedFile.MEDIA_IMAGE else GroupSharedFile.MEDIA_FILE
            val manifest = try {
                MediaVault.openRead(context, file)?.use { input ->
                    GroupSharedFile.upload(
                        media, size, msg.text, ref.mime,
                        read = { n -> readExactly(input, n) },
                        put = { box, blob -> transport.put(baseUrl, box, blob) },
                    )
                }
            } catch (_: Exception) {
                null
            } ?: return null
            val bytes = GroupSharedFile.encode(manifest)
            // Neuložený manifest nevadí — příště se jen nahraje znovu.
            r.update(groupId, msgIdHex, null) { it.copy(file = it.file?.copy(manifestB64 = java.util.Base64.getEncoder().encodeToString(bytes), at = nowMs)) }
            bytes
        }

    private fun readExactly(input: java.io.InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val k = input.read(out, off, n - off)
            if (k < 0) throw java.io.EOFException("Příloha je kratší, než se čekalo.")
            off += k
        }
        return out
    }

    /**
     * Zapečetí a rozešle jednu zprávu (kind/data) daným příjemcům se SPOLEČNÝM msgNo
     * (stejně jako dřív `send`). Vrací memberId těch, u kterých zápis prošel.
     */
    private fun fanout(
        context: Context, group: Group, kind: Byte, data: ByteArray, msgIdHex: String, timestamp: Long,
        recipients: List<String>, replyToMsgIdHex: String?, baseUrl: String, nowMs: Long,
    ): List<String> {
        val epoch = group.groupEpoch
        val msgNo = GroupSendCounter.next(context, group.groupId, epoch)
        val msgKey = GroupCrypto.messageKeyAt(GroupCrypto.senderRootKey(group.gsBase64, group.groupId, group.myMemberId, epoch), msgNo)
        val day = dayEpoch(nowMs)
        val ok = ArrayList<String>(recipients.size)
        for (r in recipients) {
            val blob = GroupEnvelope.seal(kind, data, timestamp, msgNo, msgIdHex, msgKey, group.mySignPrivateKeyBase64, group.myMemberId, epoch, group.groupId, r, replyToMsgIdHex)
            if (transport.put(baseUrl, GroupCrypto.inboxId(group.gsBase64, group.groupId, r, day), blob)) ok.add(r)
        }
        return ok
    }

    private fun send(
        context: Context, group: Group, kind: Byte, data: ByteArray, text: String,
        mediaPath: String?, chatKind: GroupChatMessage.Kind, baseUrl: String, nowMs: Long,
        replyToMsgIdHex: String? = null,
    ): SendResult {
        val group = fresh(context, group)
        // Skončená skupina (odebrán / zrušena): nikomu nic, zpráva se ani neuloží.
        if (group.isEnded) return SendResult("", 0, 0)
        val msgId = GroupCrypto.randomMsgId()
        val recipients = group.otherMembers().map { it.memberIdHex }

        // Strop velikosti (#5): přerostlá zpráva by relay odmítl (413) a věčně by se
        // resendovala. Ulož ji jako FAILED (ať ji uživatel vidí) a NEODESÍLEJ.
        if (data.size > MAX_CONTENT_BYTES) {
            repo(context).appendIfAbsent(
                group.groupId,
                GroupChatMessage(msgId, null, text, nowMs, GroupChatMessage.Status.FAILED, chatKind, mediaPath, replyToMsgIdHex = replyToMsgIdHex)
            )
            return SendResult(msgId, 0, recipients.size)
        }

        // Nejdřív DURABILNĚ ulož odchozí zprávu (SENDING). Když zápis SELŽE, neodešleme
        // nic (#2) — jinak by příjemci zprávu dostali, ale u odesílatele by v historii
        // nebyla (trvalý desync + falešný `sent>0`).
        if (repo(context).appendIfAbsent(
                group.groupId,
                GroupChatMessage(msgId, null, text, nowMs, GroupChatMessage.Status.SENDING, chatKind, mediaPath, recipients.toSet(), replyToMsgIdHex = replyToMsgIdHex, recipients = recipients.toSet())
            ) == GroupChatRepository.AppendResult.FAILED
        ) {
            return SendResult(msgId, 0, recipients.size)
        }

        val epoch = group.groupEpoch
        val msgNo = GroupSendCounter.next(context, group.groupId, epoch)
        val msgKey = GroupCrypto.messageKeyAt(
            GroupCrypto.senderRootKey(group.gsBase64, group.groupId, group.myMemberId, epoch), msgNo
        )
        val day = dayEpoch(nowMs)
        var sent = 0
        var failed = 0
        for (r in recipients) {
            val blob = GroupEnvelope.seal(
                kind, data, nowMs, msgNo, msgId, msgKey, group.mySignPrivateKeyBase64,
                group.myMemberId, epoch, group.groupId, r, replyToMsgIdHex
            )
            val inbox = GroupCrypto.inboxId(group.gsBase64, group.groupId, r, day)
            // Backoff na 409/507 řeší volající (service) — put vrací jen úspěch/neúspěch.
            if (transport.put(baseUrl, inbox, blob)) sent++ else failed++
        }
        // Solo skupina (jen já) nemá komu poslat → rovnou SENT, jinak by zpráva navždy
        // visela na SENDING (nález v3.2 A10). U ostatních jen když se KAŽDÝ put povedl.
        // Nikomu se to nepovedlo (relay nedostupný) → FAILED, ať uživatel vidí chybu a
        // tlačítko „zkusit znovu" (dřív zpráva visela na SENDING bez zpětné vazby, audit
        // skupin chyba 4). Částečné selhání zůstává SENDING a dorovná ho flushOutbox.
        val status = GroupSendLogic.statusAfterFanout(sent, failed)
        if (status != GroupChatMessage.Status.SENDING) repo(context).setStatus(group.groupId, msgId, status)
        return SendResult(msgId, sent, failed)
    }

    /**
     * Reakce (emoji, prázdné = zrušení) na [targetMsgIdHex]: aplikuje se HNED lokálně
     * (reagující = já) a rozešle všem členům jako [GroupEnvelope.KIND_REACTION]. Reakce
     * má vlastní čerstvý `msgId` (kvůli replay dedupu blobu); cíl je uvnitř dat. Best-effort.
     */
    fun sendReaction(context: Context, group: Group, targetMsgIdHex: String, emoji: String, baseUrl: String, nowMs: Long): Int {
        val group = fresh(context, group)
        if (group.isEnded) return 0
        repo(context).applyReaction(group.groupId, targetMsgIdHex, group.myMemberId, emoji)
        val recipients = group.otherMembers().map { it.memberIdHex }
        if (recipients.isEmpty()) return 0
        val data = GroupCrypto.hexToBytes(targetMsgIdHex) + emoji.toByteArray(Charsets.UTF_8)
        return fanoutControl(context, group, GroupEnvelope.KIND_REACTION, data, recipients, baseUrl, nowMs)
    }

    /**
     * Úprava (nový text) MOJÍ zprávy [targetMsgIdHex]: aplikuje se HNED lokálně (autor = já,
     * `sender=null`) a rozešle všem jako [GroupEnvelope.KIND_EDIT]. Best-effort. (Jako 1:1 sendEdit.)
     */
    fun sendEdit(context: Context, group: Group, targetMsgIdHex: String, newText: String, baseUrl: String, nowMs: Long): Int {
        val group = fresh(context, group)
        if (group.isEnded) return 0
        // Když lokální zápis selže, NEVYSÍLEJ — jinak protějšky úpravu aplikují, ale moje
        // kopie zůstane stará = tichý trvalý desync (audit groups-6). Jako send() pro nové zprávy.
        if (repo(context).applyEdit(group.groupId, targetMsgIdHex, newText, nowMs, null) != GroupChatRepository.MutationResult.UPDATED) return 0
        val recipients = group.otherMembers().map { it.memberIdHex }
        if (recipients.isEmpty()) return 0
        val data = GroupCrypto.hexToBytes(targetMsgIdHex) + newText.toByteArray(Charsets.UTF_8)
        return fanoutControl(context, group, GroupEnvelope.KIND_EDIT, data, recipients, baseUrl, nowMs)
    }

    /**
     * Smazání MOJÍ zprávy [targetMsgIdHex] PRO VŠECHNY: lokálně náhrobek (`deleteForBoth`,
     * `sender=null`) + rozeslání [GroupEnvelope.KIND_DELETE] všem. Best-effort. (Jako 1:1
     * sendDeleteForEveryone — u protějšku, který to neumí přečíst, degraduje na „smazat u mě".)
     */
    fun sendDeleteForEveryone(context: Context, group: Group, targetMsgIdHex: String, baseUrl: String, nowMs: Long): Int {
        val group = fresh(context, group)
        if (group.isEnded) return 0
        // Selhal-li lokální zápis náhrobku, NEVYSÍLEJ (stejná logika jako sendEdit; audit groups-6).
        if (repo(context).deleteForBoth(group.groupId, targetMsgIdHex, null) != GroupChatRepository.MutationResult.UPDATED) return 0
        val recipients = group.otherMembers().map { it.memberIdHex }
        if (recipients.isEmpty()) return 0
        return fanoutControl(context, group, GroupEnvelope.KIND_DELETE, GroupCrypto.hexToBytes(targetMsgIdHex), recipients, baseUrl, nowMs)
    }

    /** Rozešle jednu ŘÍDICÍ zprávu (reakce/edit/delete) všem příjemcům; vrací počet úspěšných putů. */
    private fun fanoutControl(context: Context, group: Group, kind: Byte, data: ByteArray, recipients: List<String>, baseUrl: String, nowMs: Long): Int {
        val epoch = group.groupEpoch
        val msgId = GroupCrypto.randomMsgId()
        val msgNo = GroupSendCounter.next(context, group.groupId, epoch)
        val msgKey = GroupCrypto.messageKeyAt(GroupCrypto.senderRootKey(group.gsBase64, group.groupId, group.myMemberId, epoch), msgNo)
        val day = dayEpoch(nowMs)
        var sent = 0
        for (rcpt in recipients) {
            val blob = GroupEnvelope.seal(kind, data, nowMs, msgNo, msgId, msgKey, group.mySignPrivateKeyBase64, group.myMemberId, epoch, group.groupId, rcpt)
            if (transport.put(baseUrl, GroupCrypto.inboxId(group.gsBase64, group.groupId, rcpt, day), blob)) sent++
        }
        return sent
    }

    /** Přepošle nedoručenou zprávu příjemcům, kteří ji ještě nepotvrdili (pending). */
    fun resend(context: Context, group: Group, msgIdHex: String, baseUrl: String, nowMs: Long): Int {
        val group = fresh(context, group)
        if (group.isEnded) return 0
        val msg = repo(context).getMessages(group.groupId).firstOrNull { it.outgoing && it.msgIdHex == msgIdHex } ?: return 0
        if (msg.deleted) return 0 // náhrobek se nepřeposílá (audit groups-5)
        if (msg.pendingRecipients.isEmpty()) return 0
        // Odebraní členové už nejsou v rosteru: novým GS by zprávu stejně nerozšifrovali, a
        // jejich doručenka nikdy nedorazí. Vyřaď je z pending (→ zpráva může dojít na DELIVERED)
        // a NEposílej jim — jinak by resend do jejich schránky pálil msgNo donekonečna (nález v3.2 #3).
        val roster = group.otherMembers().mapTo(HashSet()) { it.memberIdHex }
        for (gone in msg.pendingRecipients - roster) repo(context).markDeliveredBy(group.groupId, msgIdHex, gone)
        val targets = msg.pendingRecipients.filter { it in roster }
        if (targets.isEmpty()) return 0
        val epoch = group.groupEpoch
        // Resend používá STEJNÝ msgId, ale ČERSTVÝ msgNo (viz plán v3.1-#1) — jinak by
        // ho příjemcův replay-guard mohl zahodit. Dedup u příjemce je msgId-based.
        val msgNo = GroupSendCounter.next(context, group.groupId, epoch)
        val msgKey = GroupCrypto.messageKeyAt(
            GroupCrypto.senderRootKey(group.gsBase64, group.groupId, group.myMemberId, epoch), msgNo
        )
        // Sdílená příloha: přepošli manifest (nahrání se znovupoužije, dokud kousky žijí).
        // Stará fotka bez manifestu (před sdílenými přílohami) jde dál vcelku.
        val (kind, data) = when {
            msg.file != null -> GroupEnvelope.KIND_FILE to (
                ensureUploaded(context, group.groupId, msgIdHex, baseUrl, nowMs, REUSE_UPLOAD_MS) ?: run {
                    repo(context).setStatus(group.groupId, msgIdHex, GroupChatMessage.Status.FAILED)
                    return 0
                })
            msg.kind == GroupChatMessage.Kind.IMAGE -> GroupEnvelope.KIND_IMAGE to (msg.mediaPath?.let { MediaVault.readBytes(context, it) } ?: return 0)
            else -> GroupEnvelope.KIND_TEXT to msg.text.toByteArray(Charsets.UTF_8)
        }
        val day = dayEpoch(nowMs)
        var sent = 0
        for (r in targets) {
            // Zachovej odkaz odpovědi i při přeposlání — jinak by přeposlaná odpověď
            // ztratila citaci (a u příjemce by se zobrazila jako běžná zpráva).
            val blob = GroupEnvelope.seal(kind, data, msg.timestamp, msgNo, msgIdHex, msgKey, group.mySignPrivateKeyBase64, group.myMemberId, epoch, group.groupId, r, msg.replyToMsgIdHex)
            if (transport.put(baseUrl, GroupCrypto.inboxId(group.gsBase64, group.groupId, r, day), blob)) sent++
        }
        // Výsledek přeposlání promítni do stavu (DELIVERED setStatus nikdy neshodí):
        // vše prošlo → SENT, nic neprošlo → FAILED (tlačítko „zkusit znovu"), částečně → beze změny.
        val status = GroupSendLogic.statusAfterFanout(sent, targets.size - sent)
        if (status != GroupChatMessage.Status.SENDING) repo(context).setStatus(group.groupId, msgIdHex, status)
        return sent
    }

    /**
     * Doručí uvázlé odchozí zprávy (relay byl při odeslání dole). Volá se po ÚSPĚŠNÉM
     * pollu ze služby — přes výpadek by [resend] zbytečně pálil `msgNo`. Míří jen na
     * zprávy s NEpotvrzenými příjemci a staršími než [RESEND_MIN_AGE_MS] (ať nezávodí
     * s čerstvým odesláním z UI). Vrací počet znovuodeslaných blobů.
     */
    fun flushOutbox(context: Context, group: Group): Int {
        val baseUrl = SettingsRepository(context).getRelayUrl()
        if (baseUrl.isBlank()) return 0
        val now = System.currentTimeMillis()
        val stuck = repo(context).getMessages(group.groupId).filter {
            it.outgoing && !it.deleted && it.pendingRecipients.isNotEmpty() &&
                (now - it.timestamp) in (RESEND_MIN_AGE_MS + 1) until RESEND_MAX_AGE_MS
        }
        var resent = 0
        for (m in stuck) {
            val key = group.groupId + ":" + m.msgIdHex
            val last = lastResendAt[key]
            if (!GroupSendLogic.resendDue(now - m.timestamp, last?.let { now - it }, RESEND_MIN_AGE_MS)) continue
            lastResendAt[key] = now
            resent += resend(context, group, m.msgIdHex, baseUrl, now)
        }
        return resent
    }

    // --- příjem ---

    private enum class Outcome { HANDLED, QUARANTINED, FAILED_WRITE }

    fun poll(context: Context, group: Group, baseUrl: String, nowMs: Long, waitSeconds: Int): PollResult {
        // Skončená skupina se nepolluje (nikdo mi už neposílá; šetří Tor i baterii).
        if (group.isEnded) return PollResult(0, 0, reachable = true)
        val gid = group.groupId
        var received = 0
        var failed = 0

        // 1) Zkus znovu odložené bloby (karanténa) — třeba se mezitím spravila epocha/roster.
        for (p in BlobQuarantine.takeAll(context, gid)) {
            when (processBlob(context, group, p.blob, baseUrl, nowMs, fromQuarantine = true)) {
                Outcome.HANDLED -> { p.token?.let { BlobQuarantine.discard(context, gid, it) }; received++ }
                Outcome.QUARANTINED -> {} // zůstává (takeAll ho re-queuel), zkusí se příště
                Outcome.FAILED_WRITE -> failed++
            }
        }

        // 2) Poll mojí příchozí schránky. VČEREJŠÍ schránku (překryv přelomu dne) NEkontroluj
        // každý cyklus — byl by to druhý onion request navíc pořád dokola (nález v3.2 A1). Jen
        // jednou za den + prvních PREV_INBOX_GRACE_MS po přelomu, jako 1:1 RelaySync.
        val day = dayEpoch(nowMs)
        val msIntoDay = nowMs - day * DAY_MS
        val checkPrev = msIntoDay < PREV_INBOX_GRACE_MS || lastPrevInboxCheck[gid] != day
        val inboxToday = GroupCrypto.inboxId(group.gsBase64, gid, group.myMemberId, day)
        val mailboxes = ArrayList<Pair<String, Int>>(2)
        mailboxes.add(inboxToday to waitSeconds)
        if (checkPrev) {
            lastPrevInboxCheck[gid] = day
            mailboxes.add(GroupCrypto.inboxId(group.gsBase64, gid, group.myMemberId, day - 1) to 0)
        }
        var reachable = false
        for ((mbox, wait) in mailboxes) {
            val fetched = try {
                transport.get(baseUrl, mbox, wait)
            } catch (_: Exception) {
                failed++
                continue
            }
            reachable = true // server ODPOVĚDĚL (i kdyby pak selhal zápis, spojení je v pořádku)
            if (fetched.blobs.isEmpty()) continue
            var anyFailedWrite = false
            for (blob in fetched.blobs) {
                when (processBlob(context, group, blob, baseUrl, nowMs, fromQuarantine = false)) {
                    Outcome.HANDLED -> received++
                    Outcome.QUARANTINED -> received++ // durabilně odloženo → smí se ACKnout
                    Outcome.FAILED_WRITE -> { anyFailedWrite = true; failed++ }
                }
            }
            // ACK (relay smaže) JEN když KAŽDÝ blob dávky durabilně dopadl.
            if (!anyFailedWrite) transport.ack(baseUrl, mbox, fetched.ackSeq)
        }
        return PollResult(received, failed, reachable)
    }

    private fun processBlob(context: Context, group: Group, blob: ByteArray, baseUrl: String, nowMs: Long, fromQuarantine: Boolean): Outcome {
        val gid = group.groupId
        // Už zpracované (relay ho nabídl znovu) → nic neděláme, ale je „vyřízené".
        if (!ReplayGuard.isNew(context, gid, blob)) return Outcome.HANDLED

        val header = GroupEnvelope.readHeader(blob) ?: return quarantineOrFail(context, gid, blob, fromQuarantine)
        // Strop msgNo (#1, kritická): `msgNo` je v NEautentizované hlavičce a
        // `messageKeyAt` je O(msgNo). Absurdní hodnota = útok/junk → zahoď BEZ derivace
        // (ACK-delete). Legitimní zpráva takový msgNo nikdy nenese (viz MAX_RECV_MSG_NO).
        if (header.msgNo > MAX_RECV_MSG_NO) return Outcome.HANDLED
        // Epoch filtr: jiná epocha než moje → neumím odvodit klíč (starý GS smazán /
        // jsem pozadu). Odlož do LOKÁLNÍ karantény a zkoušej znovu; po resyncu (fáze 5)
        // se epocha srovná a blob se dobere. Pozor: karanténa má strop (30 dní / 30 ks /
        // 24 MB) — resync musí proběhnout dřív, než odložený blob vyprší.
        if (header.groupEpoch != group.groupEpoch) return quarantineOrFail(context, gid, blob, fromQuarantine)

        // Pubkey odesílatele STRIKTNĚ podle memberId z hlavičky (jinak padá anti-impersonation).
        val senderPub = group.memberSignKey(header.senderMemberIdHex)
            ?: return quarantineOrFail(context, gid, blob, fromQuarantine)

        val msgKey = GroupCrypto.messageKeyAt(
            GroupCrypto.senderRootKey(group.gsBase64, gid, header.senderMemberIdHex, header.groupEpoch), header.msgNo
        )
        return when (val opened = GroupEnvelope.open(blob, msgKey, senderPub, gid, group.myMemberId)) {
            is GroupEnvelope.Result.Ok -> handleOpened(context, group, blob, opened, baseUrl, nowMs, fromQuarantine)
            GroupEnvelope.Result.Unreadable -> quarantineOrFail(context, gid, blob, fromQuarantine)
        }
    }

    private fun handleOpened(context: Context, group: Group, blob: ByteArray, ok: GroupEnvelope.Result.Ok, baseUrl: String, nowMs: Long, fromQuarantine: Boolean): Outcome {
        val gid = group.groupId
        val r = repo(context)
        when (val c = ok.content) {
            is GroupEnvelope.Opened.Receipt -> {
                // Doručenka od ok.senderMemberIdHex potvrzuje MOJI zprávu c.ackedMsgIdHex.
                if (r.markDeliveredBy(gid, c.ackedMsgIdHex, ok.senderMemberIdHex) == GroupChatRepository.MutationResult.FAILED) {
                    return Outcome.FAILED_WRITE
                }
                ReplayGuard.remember(context, gid, blob)
                return Outcome.HANDLED
            }
            is GroupEnvelope.Opened.Reaction -> {
                // Reagující = odesílatel. Cíl nemusí být v historii (reakce dorazila dřív /
                // na neznámou zprávu) → NOT_FOUND se tiše zahodí (ACK), jen zápis selhá → retry.
                if (r.applyReaction(gid, c.targetMsgIdHex, ok.senderMemberIdHex, c.emoji) == GroupChatRepository.MutationResult.FAILED) {
                    return Outcome.FAILED_WRITE
                }
                ReplayGuard.remember(context, gid, blob)
                return Outcome.HANDLED
            }
            is GroupEnvelope.Opened.Edit -> {
                // Autor úpravy = odesílatel; smí upravit JEN svou zprávu (sender = ok.senderMemberIdHex).
                // Když cíl ještě není (úprava dorazila dřív), odlož do KARANTÉNY a zkus později —
                // jinak by se úprava ztratila. Náhrobek/starší úprava řeší applyEdit (UPDATED bez změny).
                return when (r.applyEdit(gid, c.targetMsgIdHex, c.newText, c.timestamp, ok.senderMemberIdHex)) {
                    GroupChatRepository.MutationResult.FAILED -> Outcome.FAILED_WRITE
                    GroupChatRepository.MutationResult.NOT_FOUND -> quarantineOrFail(context, gid, blob, fromQuarantine)
                    GroupChatRepository.MutationResult.UPDATED -> { ReplayGuard.remember(context, gid, blob); Outcome.HANDLED }
                }
            }
            is GroupEnvelope.Opened.Delete -> {
                // Smazání pro všechny; autor smí smazat JEN svou zprávu. Chybějící cíl → KARANTÉNA
                // (smazání se dobere, až zpráva dorazí — jinak by smazaná zpráva zůstala viset).
                return when (r.deleteForBoth(gid, c.targetMsgIdHex, ok.senderMemberIdHex)) {
                    GroupChatRepository.MutationResult.FAILED -> Outcome.FAILED_WRITE
                    GroupChatRepository.MutationResult.NOT_FOUND -> quarantineOrFail(context, gid, blob, fromQuarantine)
                    GroupChatRepository.MutationResult.UPDATED -> { ReplayGuard.remember(context, gid, blob); Outcome.HANDLED }
                }
            }
            is GroupEnvelope.Opened.File -> {
                val m = c.manifest
                val manifestB64 = java.util.Base64.getEncoder().encodeToString(c.raw)
                val ref = GroupFileRef(manifestB64, m.mime, m.size, nowMs, GroupFileRef.State.PENDING)
                val chatKind = if (m.isImage) GroupChatMessage.Kind.IMAGE else GroupChatMessage.Kind.FILE
                val text = if (m.isImage) "" else GroupMediaStore.safeDisplayName(m.name)
                val msg = GroupChatMessage(ok.msgIdHex, ok.senderMemberIdHex, text, c.timestamp, GroupChatMessage.Status.SENT, chatKind, null, replyToMsgIdHex = ok.replyToMsgIdHex, file = ref)
                when (r.appendIfAbsent(gid, msg)) {
                    GroupChatRepository.AppendResult.ADDED -> {}
                    GroupChatRepository.AppendResult.DUPLICATE -> {
                        // Znovu nahraná příloha (po mé žádosti): nový manifest nahradí starý —
                        // ale JEN u nestažené přílohy téhož druhu (text se v přílohu nezmění).
                        val res = r.update(gid, ok.msgIdHex, ok.senderMemberIdHex) { cur ->
                            val f = cur.file
                            if (cur.deleted || cur.mediaPath != null || f == null || cur.kind != chatKind || f.manifestB64 == manifestB64) null
                            else cur.copy(file = f.copy(manifestB64 = manifestB64, mime = m.mime, size = m.size, at = nowMs, state = GroupFileRef.State.PENDING))
                        }
                        if (res == GroupChatRepository.MutationResult.FAILED) return Outcome.FAILED_WRITE
                    }
                    GroupChatRepository.AppendResult.FAILED -> return Outcome.FAILED_WRITE
                }
                ReplayGuard.remember(context, gid, blob)
                sendReceipt(context, group, ok.senderMemberIdHex, ok.msgIdHex, baseUrl, nowMs)
                return Outcome.HANDLED
            }
            is GroupEnvelope.Opened.FileRequest -> {
                // Žádost o znovu nahrání MOJÍ přílohy. Jen člen, kterému byla původně poslaná
                // (jinak by nově přidaný člen žádostí vylákal přílohu z doby před svým příchodem).
                // Samotné nahrání až v [processTransfers] — ne v rouře příjmu (trvá, a nesmí
                // blokovat ACK). Neznámý cíl / smazaná / cizí → tiše zahodit.
                val requester = ok.senderMemberIdHex
                val res = r.update(gid, c.targetMsgIdHex, null) { cur ->
                    val f = cur.file
                    when {
                        cur.deleted || f == null || cur.mediaPath == null -> null
                        cur.recipients.isNotEmpty() && requester !in cur.recipients -> null
                        requester in f.requestedBy -> null
                        else -> cur.copy(file = f.copy(requestedBy = f.requestedBy + requester))
                    }
                }
                if (res == GroupChatRepository.MutationResult.FAILED) return Outcome.FAILED_WRITE
                ReplayGuard.remember(context, gid, blob)
                return Outcome.HANDLED
            }
            is GroupEnvelope.Opened.Text, is GroupEnvelope.Opened.Image -> {
                val (chatKind, text, mediaPath) = when (c) {
                    is GroupEnvelope.Opened.Text -> Triple(GroupChatMessage.Kind.TEXT, c.text, null)
                    is GroupEnvelope.Opened.Image -> {
                        // Fotku ulož na disk PŘED zápisem do historie; null = selhání zápisu.
                        val path = GroupMediaStore.save(context, gid, c.bytes) ?: return Outcome.FAILED_WRITE
                        Triple(GroupChatMessage.Kind.IMAGE, "", path)
                    }
                    else -> return Outcome.FAILED_WRITE // nedosažitelné
                }
                val msg = GroupChatMessage(ok.msgIdHex, ok.senderMemberIdHex, text, ok.content.timestamp, GroupChatMessage.Status.SENT, chatKind, mediaPath, replyToMsgIdHex = ok.replyToMsgIdHex)
                return when (r.appendIfAbsent(gid, msg)) {
                    GroupChatRepository.AppendResult.ADDED, GroupChatRepository.AppendResult.DUPLICATE -> {
                        ReplayGuard.remember(context, gid, blob)
                        // Pošli (i u DUPLICATE přepošli — mohla se ztratit) doručenku odesílateli. Best-effort.
                        sendReceipt(context, group, ok.senderMemberIdHex, ok.msgIdHex, baseUrl, nowMs)
                        Outcome.HANDLED
                    }
                    GroupChatRepository.AppendResult.FAILED -> {
                        // Ukliď právě uloženou osiřelou fotku (#3) — jinak by ji každý
                        // retry ukládal znovu (hromadění ~1,9 MB souborů).
                        mediaPath?.let { runCatching { java.io.File(it).delete() } }
                        Outcome.FAILED_WRITE
                    }
                }
            }
        }
    }

    // --- sdílené přílohy: stahování a žádosti ---

    /** Výsledek stažení jedné přílohy. */
    internal enum class Download { DONE, EXPIRED, RETRY }

    /**
     * Po úspěšném pollu (volá služba): (1) obslouží žádosti o znovu nahrání MÝCH příloh,
     * (2) stáhne čekající PŘÍCHOZÍ přílohy. Vrací počet změněných zpráv (UI se překreslí
     * samo — čte historii periodicky).
     */
    fun processTransfers(context: Context, group: Group): Int {
        val baseUrl = SettingsRepository(context).getRelayUrl()
        if (baseUrl.isBlank()) return 0
        return processTransfers(context, group, baseUrl, System.currentTimeMillis())
    }

    internal fun processTransfers(context: Context, group: Group, baseUrl: String, nowMs: Long): Int {
        val group = fresh(context, group)
        if (group.isEnded) return 0
        val gid = group.groupId
        val r = repo(context)
        var changed = 0
        val msgs = r.getMessages(gid)

        // 1) Žádosti o znovu nahrání — jen členům, kteří ve skupině pořád jsou.
        val roster = group.otherMembers().mapTo(HashSet()) { it.memberIdHex }
        for (m in msgs) {
            val f = m.file ?: continue
            if (!m.outgoing || f.requestedBy.isEmpty()) continue
            val targets = f.requestedBy.filter { it in roster }
            val manifest = if (m.deleted || m.mediaPath == null || targets.isEmpty()) null
            else ensureUploaded(context, gid, m.msgIdHex, baseUrl, nowMs, REQUEST_REUSE_MS) ?: continue // relay nedostupný → příště
            val served = if (manifest == null) emptyList()
            else fanout(context, group, GroupEnvelope.KIND_FILE, manifest, m.msgIdHex, m.timestamp, targets, m.replyToMsgIdHex, baseUrl, nowMs)
            // Vyřízené (a ty, komu už není co poslat) z fronty žádostí odeber.
            val drop = if (manifest == null) f.requestedBy else f.requestedBy.filter { it !in roster }.toSet() + served
            if (drop.isNotEmpty()) {
                r.update(gid, m.msgIdHex, null) { cur -> cur.file?.let { cur.copy(file = it.copy(requestedBy = it.requestedBy - drop)) } }
                changed++
            }
        }

        // 2) Stažení čekajících příchozích příloh.
        for (m in msgs) {
            val f = m.file ?: continue
            if (m.outgoing || m.deleted || f.state != GroupFileRef.State.PENDING || m.mediaPath != null) continue
            val b64 = f.manifestB64 ?: continue
            val manifest = runCatching { GroupSharedFile.decode(java.util.Base64.getDecoder().decode(b64)) }.getOrNull()
            val (result, path) = if (manifest == null) Download.EXPIRED to null else download(context, gid, manifest, baseUrl)
            val sender = m.senderMemberIdHex
            val res = when (result) {
                Download.RETRY -> continue
                Download.DONE -> r.update(gid, m.msgIdHex, sender) { cur ->
                    // Mezitím smazaná / nahrazená novým manifestem → stažený soubor nepoužij.
                    if (cur.deleted || cur.file?.manifestB64 != b64) null
                    else cur.copy(mediaPath = path, file = cur.file.copy(state = GroupFileRef.State.DONE))
                }
                Download.EXPIRED -> r.update(gid, m.msgIdHex, sender) { cur ->
                    if (cur.file?.manifestB64 != b64 || cur.file.state != GroupFileRef.State.PENDING) null
                    else cur.copy(file = cur.file.copy(state = GroupFileRef.State.EXPIRED))
                }
            }
            // Soubor stáhnutý, ale nezapsaný do historie (nebo zahozený) → ukliď ho.
            val used = res == GroupChatRepository.MutationResult.UPDATED &&
                r.getMessages(gid).any { it.msgIdHex == m.msgIdHex && it.mediaPath == path }
            if (path != null && !used) runCatching { java.io.File(path).delete() }
            changed++
        }
        return changed
    }

    /**
     * Stáhne kousky přílohy ze sdílených schránek (BEZ potvrzení — kousky jsou pro všechny
     * členy, vyprší až TTL) a složí je do šifrovaného souboru. Prázdná schránka nebo žádný
     * blob se správným otiskem = kousky vypršely ([Download.EXPIRED]); síťová chyba =
     * zkusit příště ([Download.RETRY]).
     */
    internal fun download(context: Context, groupId: String, m: GroupSharedFile.Manifest, baseUrl: String): Pair<Download, String?> {
        val parts = ArrayList<java.io.File>(m.chunks.size)
        fun cleanup() = parts.forEach { runCatching { it.delete() } }
        try {
            for ((i, chunk) in m.chunks.withIndex()) {
                val fetched = try {
                    transport.get(baseUrl, chunk.mailboxId, 0)
                } catch (_: Exception) {
                    cleanup(); return Download.RETRY to null
                }
                val plain = fetched.blobs.firstNotNullOfOrNull { GroupSharedFile.decryptChunk(m, i, it) }
                    ?: run { cleanup(); return Download.EXPIRED to null }
                val part = GroupMediaStore.newFile(context, groupId, "part") ?: run { cleanup(); return Download.RETRY to null }
                parts.add(part)
                MediaVault.writeBytes(context, part, plain)
            }
            val name = if (m.isImage) "photo.jpg" else m.name
            val out = GroupMediaStore.newFile(context, groupId, name) ?: run { cleanup(); return Download.RETRY to null }
            val streams = parts.map { MediaVault.openRead(context, it) ?: throw java.io.IOException("část chybí") }
            val written = java.io.SequenceInputStream(java.util.Collections.enumeration(streams)).use { input ->
                MediaVault.write(context, out, input, GroupSharedFile.MAX_BYTES)
            }
            cleanup()
            if (written != m.size) {
                runCatching { out.delete() }
                return Download.EXPIRED to null
            }
            return Download.DONE to out.absolutePath
        } catch (_: Exception) {
            cleanup()
            return Download.RETRY to null
        }
    }

    /**
     * Požádá autora o znovu nahrání přílohy, jejíž kousky vypršely. Vrací true, když se
     * žádost odeslala (stav → REQUESTED; nový manifest ho vrátí na PENDING).
     */
    fun requestFile(context: Context, group: Group, msgIdHex: String, senderMemberIdHex: String, baseUrl: String, nowMs: Long): Boolean {
        val group = fresh(context, group)
        if (group.isEnded || baseUrl.isBlank()) return false
        if (group.otherMembers().none { it.memberIdHex == senderMemberIdHex }) return false
        val ok = try {
            fanout(context, group, GroupEnvelope.KIND_FILE_REQUEST, GroupCrypto.hexToBytes(msgIdHex), GroupCrypto.randomMsgId(), nowMs, listOf(senderMemberIdHex), null, baseUrl, nowMs).isNotEmpty()
        } catch (_: Exception) {
            false
        }
        if (ok) repo(context).update(group.groupId, msgIdHex, senderMemberIdHex) { cur ->
            cur.file?.takeIf { it.state == GroupFileRef.State.EXPIRED }?.let { cur.copy(file = it.copy(state = GroupFileRef.State.REQUESTED)) }
        }
        return ok
    }

    private fun sendReceipt(context: Context, group: Group, toMemberId: String, ackedMsgIdHex: String, baseUrl: String, nowMs: Long) {
        try {
            val epoch = group.groupEpoch
            val msgNo = GroupSendCounter.next(context, group.groupId, epoch)
            val msgKey = GroupCrypto.messageKeyAt(
                GroupCrypto.senderRootKey(group.gsBase64, group.groupId, group.myMemberId, epoch), msgNo
            )
            val blob = GroupEnvelope.seal(
                GroupEnvelope.KIND_RECEIPT, GroupCrypto.hexToBytes(ackedMsgIdHex), nowMs, msgNo,
                GroupCrypto.randomMsgId(), msgKey, group.mySignPrivateKeyBase64, group.myMemberId,
                epoch, group.groupId, toMemberId
            )
            transport.put(baseUrl, GroupCrypto.inboxId(group.gsBase64, group.groupId, toMemberId, dayEpoch(nowMs)), blob)
        } catch (_: Exception) {
            // Ztráta doručenky se sama zahojí: odesílatel po chvíli přepošle, dostanu DUPLICATE,
            // a doručenku pošlu znovu.
        }
    }

    private fun quarantineOrFail(context: Context, groupId: String, blob: ByteArray, fromQuarantine: Boolean): Outcome {
        if (fromQuarantine) return Outcome.QUARANTINED // už leží v karanténě (takeAll ho re-queuel)
        return if (BlobQuarantine.save(context, groupId, blob)) Outcome.QUARANTINED else Outcome.FAILED_WRITE
    }
}
