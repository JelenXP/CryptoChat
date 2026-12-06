package com.jelenxp.cryptochat.chat

/**
 * Jedna zpráva ve skupinové konverzaci. Na rozdíl od 1:1 [ChatMessage] nese
 * [senderMemberIdHex] — kdo ve skupině zprávu poslal (`null` = já, odchozí).
 *
 * [msgIdHex] je stabilní ID z obálky ([GroupEnvelope.Result.Ok.msgIdHex]) a slouží
 * jako klíč deduplikace (resend/replay nesmí zprávu zobrazit dvakrát).
 */
data class GroupChatMessage(
    val msgIdHex: String,
    val senderMemberIdHex: String?,
    val text: String,
    val timestamp: Long,
    val status: Status,
    val kind: Kind = Kind.TEXT,
    val mediaPath: String? = null,
    /**
     * U ODCHOZÍ zprávy: memberId příjemců, kteří ještě NEpotvrdili doručení
     * (podepsanou doručenkou). Prázdné = doručeno všem → [Status.DELIVERED].
     */
    val pendingRecipients: Set<String> = emptySet(),
    /** Reakce na tuhle zprávu: `reactorMemberIdHex → emoji`. Zrušená = klíč chybí. */
    val reactions: Map<String, String> = emptyMap(),
    /**
     * Když je tahle zpráva ODPOVĚDÍ, `msgId` (hex) citované zprávy; jinak null. Citovaný
     * text se dohledá LOKÁLNĚ v historii (po drátě jede jen odkaz, jako 1:1 `replyToWireId`).
     * Nastaví se jednou při vzniku zprávy a přežije dedup (je součástí objektu).
     */
    val replyToMsgIdHex: String? = null,
    /** Kdy byla zpráva upravena (null = neupravená). Náhrobek je vůči úpravě imunní (jako 1:1). */
    val editedAt: Long? = null,
    /** Náhrobek: smazaná pro všechny (nebo u mě) — vykreslí se jako šedé „Smazáno" (jako 1:1). */
    val deleted: Boolean = false,
    /**
     * U ODCHOZÍ zprávy: komu se při odeslání posílala (memberId). Spolu s
     * [pendingRecipients] dává „doručeno 3 z 5". Prázdné = starší záznam (před touto
     * evidencí) — info o doručení se pak dopočítá z aktuálního rosteru.
     */
    val recipients: Set<String> = emptySet(),
    /**
     * Sdílená příloha ([GroupSharedFile]) u fotky/souboru: manifest a stav stažení.
     * Null = text, nebo stará fotka poslaná vcelku (před sdílenými přílohami).
     */
    val file: GroupFileRef? = null,
) {
    /** Odchozí = poslal jsem já. Systémové zprávy odchozí NEJSOU (nemají stav). */
    val outgoing: Boolean get() = senderMemberIdHex == null && !isSystem

    /** Systémová (událost členství) — nekreslí se jako bublina, ale jako oddělovač. */
    val isSystem: Boolean get() = kind == Kind.SYSTEM_JOIN || kind == Kind.SYSTEM_LEAVE || kind == Kind.SYSTEM_ADMIN

    enum class Status { SENDING, SENT, DELIVERED, FAILED }

    /**
     * TEXT/IMAGE = běžná zpráva. SYSTEM_JOIN/SYSTEM_LEAVE = událost členství (kdo se
     * připojil / byl odebrán) — vzniká LOKÁLNĚ z diffu rosteru (nejde po drátě), text
     * nese už rozřešené jméno (lokální kontakt má přednost), kreslí se jako oddělovač.
     */
    enum class Kind { TEXT, IMAGE, SYSTEM_JOIN, SYSTEM_LEAVE, FILE, SYSTEM_ADMIN }
}

/**
 * Stav sdílené přílohy u zprávy. U PŘÍCHOZÍ: [state] říká, jestli je stažená
 * (`mediaPath` pak ukazuje na soubor), čeká, nebo kousky na relayi vypršely. U
 * ODCHOZÍ: [manifestB64] je poslední nahrání (null = ještě nenahráno), [at] jeho čas
 * (kvůli znovupoužití, dokud kousky na relayi žijí) a [requestedBy] členové, kteří
 * požádali o znovu nahrání.
 */
data class GroupFileRef(
    val manifestB64: String? = null,
    val mime: String = "",
    val size: Long = 0,
    val at: Long = 0,
    val state: State = State.PENDING,
    val requestedBy: Set<String> = emptySet(),
) {
    enum class State { PENDING, DONE, EXPIRED, REQUESTED }
}
