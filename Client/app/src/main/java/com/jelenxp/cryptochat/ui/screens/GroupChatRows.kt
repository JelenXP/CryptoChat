package com.jelenxp.cryptochat.ui.screens

import com.jelenxp.cryptochat.chat.GroupChatMessage
import java.time.Instant
import java.time.ZoneId

/**
 * Řádky skupinové konverzace = zprávy + oddělovače DNŮ (jako 1:1 `ChatScreenLogic`).
 * Vytaženo z composable, ať jde otestovat (pravidlo 2). Den se počítá v LOKÁLNÍ
 * zóně (shodně s `ChatScreenLogic.dayLabel`, které porovnává proti `LocalDate.now`).
 */
object GroupChatRows {

    /** Zprávy jednoho odesílatele do téhle prodlevy tvoří jeden „blok" (jméno a avatar jednou). */
    const val RUN_GAP_MS = 5 * 60 * 1000L

    sealed interface Row {
        val key: String
        data class Day(val epochDay: Long) : Row {
            override val key get() = "day_$epochDay"
        }
        /** Čára „Nové zprávy" nad první nepřečtenou příchozí zprávou (jako 1:1). */
        data class Unread(val count: Int) : Row {
            override val key get() = "unread_divider"
        }
        /**
         * Zpráva. [firstInRun] = první v bloku zpráv stejného odesílatele (ukaž jméno, větší
         * mezera nad ní), [lastInRun] = poslední v bloku (ukaž avatar u příchozí).
         */
        data class Msg(
            val message: GroupChatMessage,
            val firstInRun: Boolean = true,
            val lastInRun: Boolean = true,
        ) : Row {
            // Klíč musí být unikátní i při KOLIZI msgId: repo záměrně drží dvě zprávy se
            // stejným msgId od různých odesílatelů (anti-cenzura), takže `msgId` sám by
            // LazyColumn shodil na „Key already used". Identita řádku = (sender, msgId),
            // stejně jako dedup v GroupChatRepository. (Audit 2026-08-03-groups-2, kritická.)
            override val key get() = (message.senderMemberIdHex ?: "") + ":" + message.msgIdHex
        }
    }

    /** Epoch-day v lokální zóně (pro seskupení podle kalendářního dne). */
    fun epochDayOf(timestampMs: Long): Long =
        Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()

    /** Patří [b] do stejného bloku jako předchozí [a]? (stejný směr i odesílatel, krátká prodleva) */
    internal fun sameRun(a: GroupChatMessage, b: GroupChatMessage): Boolean =
        !a.isSystem && !b.isSystem &&
            a.outgoing == b.outgoing &&
            (a.outgoing || a.senderMemberIdHex == b.senderMemberIdHex) &&
            b.timestamp - a.timestamp in 0..RUN_GAP_MS

    /**
     * Seřadí podle času, vloží [Row.Day] před první zprávu každého nového dne a [Row.Unread]
     * nad první z posledních [unreadCount] příchozích (nesystémových) zpráv. Blok zpráv
     * nepřekročí den ani čáru nepřečtených (tam začíná nový).
     */
    fun build(messages: List<GroupChatMessage>, unreadCount: Int = 0): List<Row> {
        val sorted = messages.sortedBy { it.timestamp }
        val firstUnread: GroupChatMessage? = if (unreadCount <= 0) null else {
            sorted.filter { !it.outgoing && !it.isSystem }.let { inc ->
                if (unreadCount <= inc.size) inc[inc.size - unreadCount] else null
            }
        }
        // 1) průchod: kde začíná blok
        val starts = BooleanArray(sorted.size)
        var lastDay = Long.MIN_VALUE
        for ((i, m) in sorted.withIndex()) {
            val day = epochDayOf(m.timestamp)
            starts[i] = i == 0 || day != lastDay || m === firstUnread || !sameRun(sorted[i - 1], m)
            lastDay = day
        }
        val rows = ArrayList<Row>(sorted.size + 4)
        lastDay = Long.MIN_VALUE
        for ((i, m) in sorted.withIndex()) {
            val day = epochDayOf(m.timestamp)
            if (day != lastDay) {
                rows.add(Row.Day(day))
                lastDay = day
            }
            if (m === firstUnread) rows.add(Row.Unread(unreadCount))
            val last = i == sorted.lastIndex || starts[i + 1]
            rows.add(Row.Msg(m, firstInRun = starts[i], lastInRun = last))
        }
        return rows
    }

    /**
     * Stálý index barvy odesílatele v paletě o [paletteSize] barvách (jako u WhatsApp/Signal
     * - každý člen má „svou" barvu jména). Deterministický z memberId, takže se nemění mezi
     * spuštěními ani zařízeními. Prázdné/neznámé id → 0.
     */
    fun senderColorIndex(memberIdHex: String?, paletteSize: Int): Int {
        if (paletteSize <= 0) return 0
        if (memberIdHex.isNullOrEmpty()) return 0
        var h = 0
        for (c in memberIdHex) h = h * 31 + c.code
        return Math.floorMod(h, paletteSize)
    }
}
