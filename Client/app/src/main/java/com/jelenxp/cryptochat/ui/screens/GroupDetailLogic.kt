package com.jelenxp.cryptochat.ui.screens

import com.jelenxp.cryptochat.data.Contact

/** Čistá logika detailu skupiny (vytažená z composable kvůli testům, pravidlo 2). */
object GroupDetailLogic {

    /**
     * Kontakty, které má smysl nabídnout k pozvání: mají klíč, umí skupiny ([canGroups])
     * a NEJSOU už členy. Člen = kontakt navázaný ([links]: memberId → contactId) na
     * memberId, které je v aktuálním rosteru ([rosterIds]). Zastaralá vazba po odebrání
     * (memberId už v rosteru není) pozvání neblokuje - jako `GroupActions.invite`.
     */
    fun invitableContacts(
        contacts: List<Contact>,
        links: Map<String, String>,
        rosterIds: Set<String>,
        canGroups: (Contact) -> Boolean,
    ): List<Contact> {
        val memberContactIds = links.filterKeys { it in rosterIds }.values.toSet()
        return contacts.filter { it.keyBase64 != null && it.id !in memberContactIds && canGroups(it) }
    }

    /** Kontakt, jehož 1:1 chat otevřít po klepnutí na člena (ne já, jen navázaný a existující). */
    fun contactForMember(
        memberIdHex: String,
        myMemberId: String,
        links: Map<String, String>,
        contacts: List<Contact>,
    ): Contact? {
        if (memberIdHex == myMemberId) return null
        val cid = links[memberIdHex] ?: return null
        return contacts.firstOrNull { it.id == cid }
    }
}
