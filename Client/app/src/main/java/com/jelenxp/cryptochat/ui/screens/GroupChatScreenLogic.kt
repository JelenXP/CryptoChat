package com.jelenxp.cryptochat.ui.screens

import com.jelenxp.cryptochat.chat.GroupChatMessage

/**
 * Čistá logika skupinové konverzace — vytažená z `@Composable` kvůli testovatelnosti
 * (pravidlo projektu, viz [ChatScreenLogic]). Dnes řeší dohledání citace u odpovědí;
 * záměrně STEJNÁ sémantika jako 1:1 [ChatScreenLogic] (parita chování).
 */
object GroupChatScreenLogic {

    /** Co ukázat u přílohy (fotky/souboru) ve skupině. */
    enum class Attachment {
        /** Soubor je u mě — zobrazit / otevřít. */
        READY,
        /** Manifest dorazil, kousky se stahují (služba). */
        DOWNLOADING,
        /** Kousky na relayi vypršely — nabídnout „Požádat o znovu odeslání". */
        EXPIRED,
        /** Žádost odeslaná, čeká se na nový manifest. */
        REQUESTED,
        /** Soubor chybí a nic se s tím nedá dělat (neuložená odchozí / stará záloha). */
        MISSING,
    }

    /**
     * Stav přílohy zprávy. Rozhoduje JEN tohle — composable podle něj kreslí.
     * Odchozí bez souboru je MISSING (žádat sám sebe nedává smysl).
     */
    fun attachmentState(m: com.jelenxp.cryptochat.chat.GroupChatMessage): Attachment {
        val f = m.file
        return when {
            m.mediaPath != null -> Attachment.READY
            m.outgoing || f == null -> Attachment.MISSING
            f.state == com.jelenxp.cryptochat.chat.GroupFileRef.State.EXPIRED -> Attachment.EXPIRED
            f.state == com.jelenxp.cryptochat.chat.GroupFileRef.State.REQUESTED -> Attachment.REQUESTED
            f.state == com.jelenxp.cryptochat.chat.GroupFileRef.State.PENDING -> Attachment.DOWNLOADING
            else -> Attachment.MISSING
        }
    }


    /**
     * Index zpráv podle [GroupChatMessage.msgIdHex] pro rychlé dohledání citace.
     * Při kolizi `msgId` (různí odesílatelé, anti-cenzura) vyhrává POSLEDNÍ — stejně
     * jako 1:1 `wireRefIndex`; citace míří na reálné zprávy, kolize je adversariální.
     */
    fun msgIdIndex(messages: List<GroupChatMessage>): Map<String, GroupChatMessage> =
        messages.associateBy { it.msgIdHex }

    /**
     * Zpráva, na kterou se odpovídá, jen když v seznamu pořád je (jinak null) — ať
     * nepíšeme odpověď na zmizelou zprávu. Analogie 1:1 [ChatScreenLogic.survivingReply].
     */
    fun survivingReply(messages: List<GroupChatMessage>, replyTo: GroupChatMessage?): GroupChatMessage? =
        ChatSelectionLogic.survivingReply(messages, replyTo) { it.msgIdHex }

    /** Výsledek dohledání citované zprávy (jako 1:1 [ChatScreenLogic.Quote]). */
    data class Quote(
        /** Nalezená původní zpráva, nebo `null`. */
        val message: GroupChatMessage?,
        /** Odpověď odkaz nese, ale původní zpráva se nenašla (dorazila dřív / smazaná). */
        val missing: Boolean,
    )

    /**
     * Dohledá zprávu, na kterou [message] odpovídá. Tři stavy jako 1:1: není to odpověď
     * (`missing=false`, `message=null`), nalezená, a odpověď na zmizelou zprávu
     * (`missing=true` → UI ukáže „není dostupná"). Systémový řádek („X se připojil")
     * není platný cíl citace, bere se jako nedostupný. Smazaná (náhrobek) taky —
     * citovat prázdný „Deleted" by vypadalo jako rozbitá odpověď (parita s 1:1).
     */
    fun resolveQuote(message: GroupChatMessage, index: Map<String, GroupChatMessage>): Quote {
        val ref = message.replyToMsgIdHex ?: return Quote(null, missing = false)
        val found = index[ref]?.takeIf { !it.isSystem && !it.deleted }
        return Quote(found, missing = found == null)
    }

    /**
     * Smí se tahle zpráva UPRAVIT? Jen MOJE textová a ještě nesmazaná (kind==TEXT vylučuje
     * fotku i systémový řádek, outgoing vylučuje cizí). msgId je vždy (na rozdíl od 1:1
     * `wireRef`), takže se netestuje. (Jako 1:1 [ChatScreenLogic.canEdit].)
     */
    fun canEdit(message: GroupChatMessage): Boolean =
        message.outgoing && message.kind == GroupChatMessage.Kind.TEXT && !message.deleted

    /**
     * Smí se vybrané zprávy SMAZAT PRO VŠECHNY? Jen když jsou VŠECHNY moje a ještě
     * nesmazané. „Smazat u mě" jde vždy, tohle je navíc. Prázdný výběr = ne. (Jako 1:1.)
     */
    fun canDeleteForEveryone(messages: List<GroupChatMessage>): Boolean =
        messages.isNotEmpty() && messages.all { it.outgoing && !it.deleted }

    /**
     * Text ke zkopírování z vybraných zpráv, v pořadí ze [messages]. Prázdné (fotka bez
     * textu) se přeskočí; víc zpráv se spojí novým řádkem. (Jako 1:1 [ChatScreenLogic.copyText].)
     */
    fun copyText(messages: List<GroupChatMessage>, selectedIds: Set<String>): String =
        ChatSelectionLogic.copyText(messages, selectedIds, { it.msgIdHex }, { it.text })

    /**
     * Má režim úpravy PŘEŽÍT? True, jen když upravovaná zpráva ([editingId]) v seznamu
     * pořád je a NENÍ smazaná — jinak by se rozepsaný text uložil do náhrobku/neexistující
     * zprávy. null = neupravuje se → false. (Jako 1:1 [ChatScreenLogic.survivingEdit].)
     */
    fun survivingEdit(messages: List<GroupChatMessage>, editingId: String?): Boolean =
        ChatSelectionLogic.survivingEdit(messages, editingId, { it.msgIdHex }, { it.deleted })

    /** Vybrané zprávy, které v seznamu pořád jsou (zmizelé se z výběru vypustí). */
    fun survivingIds(messages: List<GroupChatMessage>, selectedIds: Set<String>): Set<String> =
        ChatSelectionLogic.survivingIds(messages, selectedIds) { it.msgIdHex }

    /** Přepne členství id ve výběru (klepnutí na vybranou zprávu ji odznačí). */
    fun toggleSelection(selectedIds: Set<String>, id: String): Set<String> =
        ChatSelectionLogic.toggleSelection(selectedIds, id)

    /**
     * Zprávy odpovídající hledání [query] (prázdný dotaz = všechny). Hledá v textu bez
     * ohledu na velikost písmen; fotky/náhrobky bez textu a systémové řádky se neshodují.
     * (Jako 1:1 [ChatScreenLogic.filterMessages].)
     */
    fun filterMessages(messages: List<GroupChatMessage>, query: String): List<GroupChatMessage> {
        val q = query.trim()
        if (q.isEmpty()) return messages
        return messages.filter { !it.isSystem && it.text.contains(q, ignoreCase = true) }
    }

    /**
     * Kolik PŘÍCHOZÍCH (nesystémových) zpráv je novějších než [seenUpTo] — počet na
     * tlačítku „skočit na konec", když uživatel odroloval nahoru (jako 1:1).
     */
    /** Stav doručení zprávy jednomu členovi. */
    enum class Delivery { DELIVERED, PENDING, LEFT }

    data class DeliveryRow(val memberIdHex: String, val name: String, val state: Delivery)

    /** Přehled doručení MOJÍ zprávy: řádky po členech + „doručeno [delivered] z [total]". */
    data class DeliveryInfo(val rows: List<DeliveryRow>, val delivered: Int, val total: Int)

    /**
     * Komu moje zpráva došla. Příjemci = ti, komu se při odeslání posílala ([GroupChatMessage.recipients]);
     * u starších záznamů bez evidence se odhadnou z aktuálních členů + nepotvrzených.
     * Kdo mezitím ze skupiny odešel/byl odebrán, je LEFT a do „z N" se nepočítá (jeho
     * doručenka už nepřijde — resend ho vyřadí z pending, takže by jinak vypadal jako doručený).
     * Pořadí: nepotvrzení, doručení, odešlí; uvnitř podle jména.
     */
    fun deliveryInfo(message: GroupChatMessage, currentOthers: Set<String>, names: Map<String, String>): DeliveryInfo {
        val recipients = message.recipients.ifEmpty { currentOthers + message.pendingRecipients }
        val rows = recipients.map { id ->
            val state = when {
                id !in currentOthers -> Delivery.LEFT
                id in message.pendingRecipients -> Delivery.PENDING
                else -> Delivery.DELIVERED
            }
            DeliveryRow(id, names[id] ?: "", state)
        }.sortedWith(compareBy({ it.state != Delivery.PENDING }, { it.state == Delivery.LEFT }, { it.name.lowercase() }))
        val counted = rows.filter { it.state != Delivery.LEFT }
        return DeliveryInfo(rows, counted.count { it.state == Delivery.DELIVERED }, counted.size)
    }

    fun newIncomingSince(messages: List<GroupChatMessage>, seenUpTo: Long): Int =
        messages.count { !it.outgoing && !it.isSystem && it.timestamp > seenUpTo }

}

/**
 * Text potvrzení odchodu ze skupiny: skončená = jen smazat lokálně, admin = zrušení pro
 * všechny, člen = odchod (ostatní to uvidí). Sdílí seznam, chat i detail skupiny.
 */
fun groupLeaveConfirmText(group: com.jelenxp.cryptochat.chat.Group): Int = when {
    group.isEnded -> com.jelenxp.cryptochat.R.string.group_delete_confirm
    group.amIAdmin -> com.jelenxp.cryptochat.R.string.group_leave_confirm_admin
    else -> com.jelenxp.cryptochat.R.string.group_leave_confirm
}

/**
 * Jaký odchod ze skupiny nabídnout. Admin, který ve skupině NENÍ sám, si musí vybrat
 * nástupce (nebo skupinu výslovně zrušit) — bez admina by se členství už nikdy nedalo
 * změnit. Admin bez dalších členů jen zruší (není komu předat).
 */
enum class GroupLeaveMode { DELETE_ENDED, MEMBER, ADMIN_ALONE, ADMIN_HANDOVER }

fun groupLeaveMode(group: com.jelenxp.cryptochat.chat.Group): GroupLeaveMode = when {
    group.isEnded -> GroupLeaveMode.DELETE_ENDED
    !group.amIAdmin -> GroupLeaveMode.MEMBER
    group.otherMembers().isEmpty() -> GroupLeaveMode.ADMIN_ALONE
    else -> GroupLeaveMode.ADMIN_HANDOVER
}

/** Kandidáti na nástupce = ostatní členové (bez mě), seřazení podle jména. */
fun groupSuccessorCandidates(group: com.jelenxp.cryptochat.chat.Group, names: Map<String, String>): List<Pair<String, String>> =
    group.otherMembers().map { it.memberIdHex to (names[it.memberIdHex] ?: it.displayName) }
        .sortedBy { it.second.lowercase() }
