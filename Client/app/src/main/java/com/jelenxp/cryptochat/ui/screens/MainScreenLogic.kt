package com.jelenxp.cryptochat.ui.screens

import com.jelenxp.cryptochat.chat.ChatMessage
import com.jelenxp.cryptochat.chat.Group
import com.jelenxp.cryptochat.chat.GroupChatMessage
import com.jelenxp.cryptochat.data.Contact

/**
 * Čistá logika seznamu kontaktů - **vytažená z `@Composable`, aby šla otestovat**
 * (viz testovací politika v `CLAUDE.md`).
 *
 * Podtitulek se schválně vrací jako [Subtitle], ne jako hotový řetězec: samotné
 * ROZHODNUTÍ (co ukázat) je tady a dá se otestovat bez Androidu, kdežto překlad
 * na text (přes `stringResource`) zůstává v composable. Bug se skrývá právě
 * v rozhodnutí - třeba v pořadí priorit (chybějící klíč musí vyhrát nad starou
 * zprávou), ne v tom, jaký string se zobrazí.
 */
object MainScreenLogic {

    /**
     * Filtr kontaktů podle hledaného textu. Prázdný dotaz = všichni; jinak
     * porovnání jména bez ohledu na velikost písmen a okolní mezery.
     */
    fun filterContacts(contacts: List<Contact>, query: String): List<Contact> {
        val q = query.trim()
        if (q.isEmpty()) return contacts
        return contacts.filter { it.name.contains(q, ignoreCase = true) }
    }

    /**
     * Seřadí kontakty podle poslední aktivity: kdo psal (nebo komu přišlo)
     * NEJNOVĚJI, je nahoře. Kontakty bez jediné zprávy spadnou dolů a mezi sebou
     * si drží dosavadní pořadí (pořadí přidání ze storage).
     *
     * Klíč se bere z [lastActivity] (id kontaktu → čas poslední zprávy v ms).
     * Chybějící záznam = žádná zpráva → `Long.MIN_VALUE`, tedy úplně dolů; díky
     * tomu je řazení jednoznačné (ne závislé na tom, jak `sortedByDescending`
     * zachází s `null`). Řazení je stabilní, takže shodné klíče (i ta spousta
     * `MIN_VALUE`) zachovají vstupní pořadí.
     */
    fun sortByActivity(contacts: List<Contact>, lastActivity: Map<String, Long>): List<Contact> =
        contacts.sortedByDescending { lastActivity[it.id] ?: Long.MIN_VALUE }

    /** Položka hlavního seznamu: 1:1 kontakt NEBO skupina (mixed, řazeno podle aktivity). */
    sealed interface HomeItem {
        val key: String
        val activity: Long

        data class C(
            val contact: Contact,
            val preview: Pair<ChatMessage?, Int>?,
            val draft: String?,
            val inviteGroupName: String? = null,
        ) : HomeItem {
            override val key get() = "c_${contact.id}"
            override val activity get() = preview?.first?.timestamp ?: Long.MIN_VALUE
        }

        data class G(
            val group: Group,
            val last: GroupChatMessage?,
            val unread: Int = 0,
            val draft: String? = null,
        ) : HomeItem {
            override val key get() = "g_${group.groupId}"
            override val activity get() = last?.timestamp ?: Long.MIN_VALUE
        }
    }

    /**
     * Sloučí kontakty a skupiny do JEDNOHO seznamu seřazeného podle poslední aktivity
     * (nejnovější nahoře) — mixed jako běžný messenger. Kontakty jdou přes stávající
     * [filterContacts]/[sortByActivity] (zachová chování 1:1 vyhledávání i řazení),
     * skupiny se filtrují prostým match jména. Vytaženo z composable (pravidlo 2, nález A6).
     */
    fun mergeHome(
        contacts: List<Contact>,
        previews: Map<String, Pair<ChatMessage?, Int>>,
        drafts: Map<String, String>,
        groups: List<Group>,
        groupPreviews: Map<String, GroupChatMessage?>,
        query: String,
        groupUnread: Map<String, Int> = emptyMap(),
        invites: Map<String, String> = emptyMap(),
    ): List<HomeItem> {
        val lastActivity = previews.mapValues { it.value.first?.timestamp ?: Long.MIN_VALUE }
        val contactItems = filterContacts(sortByActivity(contacts, lastActivity), query)
            .map { HomeItem.C(it, previews[it.id], drafts[it.id], invites[it.id]) }
        val q = query.trim()
        val groupItems = groups
            .filter { q.isEmpty() || it.name.contains(q, ignoreCase = true) }
            .map {
                HomeItem.G(
                    it, groupPreviews[it.groupId], groupUnread[it.groupId] ?: 0,
                    drafts[com.jelenxp.cryptochat.chat.GroupUnread.chatKey(it.groupId)],
                )
            }
        return (contactItems + groupItems).sortedByDescending { it.activity }
    }

    /** Co ukázat jako podtitulek kontaktu v seznamu. */
    sealed interface Subtitle {
        /** Kontakt nemá klíč - nedá se s ním zatím psát. */
        data object NoKey : Subtitle

        /** Klíč je, ale žádná zpráva zatím nedorazila. */
        data object NoMessages : Subtitle

        /** Rozepsaný neodeslaný text (má přednost před poslední zprávou). */
        data class Draft(val text: String) : Subtitle

        /** Čekající pozvánka do skupiny od tohoto kontaktu (jinak by o ní uživatel nevěděl). */
        data class Invite(val groupName: String) : Subtitle

        /**
         * Poslední zpráva je smazaná (náhrobek) - v seznamu se ukáže šedé
         * „Deleted" místo prázdna. [fromMe] = odchozí (prefix „Ty:").
         */
        data class Deleted(val fromMe: Boolean) : Subtitle

        /** Náhled poslední zprávy. [fromMe] = odchozí (prefix „Ty:"). */
        data class Last(
            val kind: ChatMessage.Kind,
            val text: String,
            val fromMe: Boolean
        ) : Subtitle
    }

    /**
     * Rozhodne, co bude v podtitulku kontaktu.
     *
     * **Priorita je záměrná:** chybějící klíč vyhraje i tehdy, když v historii
     * leží stará zpráva (třeba po obnově klíče) - jinak by seznam tvrdil, že jde
     * psát, i když ještě ne. Rozepsaný draft má přednost před poslední zprávou
     * (jako v běžných messengerech), ale ne před chybějícím klíčem.
     */
    fun contactSubtitle(
        hasKey: Boolean,
        lastMessage: ChatMessage?,
        draft: String? = null,
        inviteGroupName: String? = null,
    ): Subtitle = when {
        !hasKey -> Subtitle.NoKey
        // Pozvánka je čekající AKCE (přijmout/odmítnout) - má přednost i před konceptem.
        inviteGroupName != null -> Subtitle.Invite(inviteGroupName)
        !draft.isNullOrBlank() -> Subtitle.Draft(draft)
        lastMessage != null && lastMessage.deleted -> Subtitle.Deleted(lastMessage.outgoing)
        lastMessage != null -> Subtitle.Last(
            kind = lastMessage.kind,
            text = lastMessage.text,
            fromMe = lastMessage.outgoing
        )
        else -> Subtitle.NoMessages
    }

    /** Co ukázat jako podtitulek SKUPINY v seznamu (překlad na text je v composable). */
    sealed interface GroupSubtitle {
        data object NoMessages : GroupSubtitle
        data class Draft(val text: String) : GroupSubtitle
        /** „X se připojil(a)" / „Připojili jste se" ([you]). */
        data class Joined(val you: Boolean, val name: String) : GroupSubtitle
        data class Left(val name: String) : GroupSubtitle
        data class AdminChanged(val you: Boolean, val name: String) : GroupSubtitle
        /** Moje členství skončilo ([com.jelenxp.cryptochat.chat.GroupEnd]: odebrán / zrušena). */
        data class Ended(val reason: Int) : GroupSubtitle
        /** Smazaná zpráva - [who] = jméno odesílatele, null = já. */
        data class Deleted(val who: String?) : GroupSubtitle
        /** Běžná zpráva; [who] = null → moje („Vy:"), jinak jméno (nebo prázdné = neznámý). */
        data class Last(val who: String?, val isImage: Boolean, val text: String) : GroupSubtitle
    }

    /**
     * Podtitulek skupiny. Priorita jako u 1:1: koncept > poslední zpráva. Smazaná
     * poslední zpráva se ukáže jako „smazáno", ne jako „Jméno: " s prázdným tělem
     * (audit skupin bod 13). Jména odesílatelů jsou [names] (lokální kontakt má přednost).
     */
    fun groupSubtitle(
        last: GroupChatMessage?,
        draft: String?,
        myMemberId: String,
        names: Map<String, String>,
    ): GroupSubtitle {
        if (!draft.isNullOrBlank()) return GroupSubtitle.Draft(draft)
        if (last == null) return GroupSubtitle.NoMessages
        val who = if (last.outgoing) null else (last.senderMemberIdHex?.let { names[it] } ?: "")
        return when {
            last.kind == GroupChatMessage.Kind.SYSTEM_JOIN ->
                GroupSubtitle.Joined(last.senderMemberIdHex == myMemberId, last.text)
            last.kind == GroupChatMessage.Kind.SYSTEM_ADMIN ->
                GroupSubtitle.AdminChanged(last.senderMemberIdHex == myMemberId, last.text)
            last.kind == GroupChatMessage.Kind.SYSTEM_LEAVE ->
                com.jelenxp.cryptochat.chat.GroupSystemEvents.endedReasonOf(last, myMemberId)
                    ?.let { GroupSubtitle.Ended(it) } ?: GroupSubtitle.Left(last.text)
            last.deleted -> GroupSubtitle.Deleted(who)
            else -> GroupSubtitle.Last(
                who, last.kind == GroupChatMessage.Kind.IMAGE,
                if (last.kind == GroupChatMessage.Kind.FILE) "📎 " + last.text else last.text,
            )
        }
    }
}
