package com.jelenxp.cryptochat.chat

/**
 * Čistá rozhodovací logika odesílání do skupiny (vytažená kvůli testům).
 */
object GroupSendLogic {

    /**
     * Stav odchozí zprávy po rozeslání členům: [sent] úspěšných a [failed] neúspěšných
     * putů. Bez příjemců (solo skupina) i když vše prošlo → SENT. Nic neprošlo → FAILED
     * (uživatel musí vidět chybu a „zkusit znovu"). Částečně → SENDING (zbytek dorovná
     * automatické přeposlání; zpráva už k někomu odešla, FAILED by lhalo).
     */
    fun statusAfterFanout(sent: Int, failed: Int): GroupChatMessage.Status = when {
        failed <= 0 -> GroupChatMessage.Status.SENT
        sent <= 0 -> GroupChatMessage.Status.FAILED
        else -> GroupChatMessage.Status.SENDING
    }

    /**
     * Smí se nepotvrzená zpráva přeposlat TEĎ? Rozestupy rostou s věkem zprávy
     * (nejméně [minGapMs], jinak třetina věku: ~90 s, 2 min, 3 min … u denní zprávy ~8 h),
     * takže trvale offline člen nevyvolá „bouři" plných kopií po každém pollu (nález G6),
     * ale čerstvý výpadek se dorovná rychle. [sinceLastAttemptMs] = null → ještě se
     * nepřeposílala (rozhoduje jen věk vs. [minGapMs]).
     */
    fun resendDue(ageMs: Long, sinceLastAttemptMs: Long?, minGapMs: Long): Boolean {
        if (ageMs < minGapMs) return false
        if (sinceLastAttemptMs == null) return true
        return sinceLastAttemptMs >= maxOf(minGapMs, ageMs / 3)
    }
}
