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
}
