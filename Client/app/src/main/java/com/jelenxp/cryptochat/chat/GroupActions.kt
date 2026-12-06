package com.jelenxp.cryptochat.chat

import android.content.Context
import com.jelenxp.cryptochat.crypto.KeystoreStorageCrypto
import com.jelenxp.cryptochat.crypto.StorageCrypto
import com.jelenxp.cryptochat.data.Contact

/**
 * Orchestrace SKUPINOVÝCH akcí přes 1:1 kanál (join handshake + správa členství).
 * Sedí nad [GroupAdmin] (produkuje rostery+balíky), [GroupStore] (perzistence),
 * [GroupAdminState] (adminova mapa člen↔kontakt) a [RelaySync.sendGroupCtrl]
 * (doručení). UI (fáze 7) i příjmová cesta ([GroupCtrlReceiver]) volají tyhle
 * funkce — logika je tak testovatelná nad [FakeRelay]+[FakeStorageCrypto], zatímco
 * v composable/obrazovce zůstane jen „zavolej akci".
 *
 * Handshake (vše 1:1, gatováno [WireExt.CAP_GROUPS]):
 *  1. admin [createGroup] (skupina jen s adminem) → [invite] (INVITE nováčkovi),
 *  2. nováček [acceptInvite] (vygeneruje klíče, pošle PUBKEYS),
 *  3. admin [onPubkeysReceived] (přidá člena, rozešle BUNDLE všem).
 * Odebrání: [removeMember] (rotace GS, BUNDLE zbývajícím).
 */
object GroupActions {

    /** Admin vytvoří skupinu (zatím jen se sebou). Vrací uloženou skupinu, null při selhání zápisu. */
    fun createGroup(
        context: Context,
        groupName: String,
        myDisplayName: String,
        crypto: StorageCrypto = KeystoreStorageCrypto,
    ): Group? {
        val result = GroupAdmin.create(groupName, myDisplayName, emptyList())
        return if (GroupStore(context, crypto).upsert(result.adminGroup)) result.adminGroup else null
    }

    /**
     * Admin pozve 1:1 [contact] do skupiny: rezervuje mu memberId a pošle INVITE
     * (kartu). Idempotentní — opětovné pozvání téhož kontaktu použije týž memberId
     * a jen znovu pošle kartu. Vrací, zda se INVITE podařilo doručit (rezervace se
     * uloží tak jako tak, aby šlo poslání zopakovat).
     */
    fun invite(
        context: Context,
        group: Group,
        contact: Contact,
        crypto: StorageCrypto = KeystoreStorageCrypto,
    ): Boolean {
        if (!group.amIAdmin) return false
        val store = GroupStore(context, crypto)
        val current = store.getGroup(group.groupId) ?: group
        // Už připojený člen? Znovu ho nezveme. Ověřuj proti ROSTERU, ne jen proti mapě:
        // po odebrání může v mapě zůstat zastaralá vazba (unbind je best-effort), a ta by
        // jinak trvale bránila znovupozvání odebraného kontaktu (nález v3.2 #5).
        val boundId = GroupAdminState.memberIdForContact(context, current.groupId, contact.id, crypto)
        if (boundId != null && current.members().any { it.memberIdHex == boundId }) return false
        if (current.members().size >= GroupRoster.MAX_GROUP_MEMBERS) return false
        GroupAdminState.reserveInvite(context, current.groupId, contact.id, current.usedMemberIds, crypto) ?: return false
        val invite = GroupInvite(current.groupId, current.name, current.members().size, current.adminPublicKeyBase64)
        return RelaySync.sendGroupCtrl(context, contact, WireExt.GROUP_CTRL_INVITE, GroupInvite.encode(invite))
    }

    /**
     * Nováček přijme pozvánku: vygeneruje (nebo znovupoužije) skupinové klíče, uloží
     * je do [GroupJoinStore] (aby je [GroupControl.applyBundle] mohl adoptovat, až
     * dorazí BUNDLE) a pošle je adminovi jako PUBKEYS. Idempotentní. Vrací, zda se
     * PUBKEYS podařilo odeslat.
     */
    fun acceptInvite(
        context: Context,
        adminContact: Contact,
        invite: GroupInvite,
        myDisplayName: String,
        crypto: StorageCrypto = KeystoreStorageCrypto,
    ): Boolean {
        // Už jsem člen (BUNDLE dorazil dřív) → není co dělat, jen ukliď kartu.
        val store = GroupStore(context, crypto)
        val already = store.getGroup(invite.groupIdHex)
        if (already != null && !already.isEnded) {
            GroupInviteStore.remove(context, adminContact.id)
            return true
        }
        // Znovupozvání po odebrání: starý (skončený) záznam zahoď, ať se nováček připojí
        // čistě (nové klíče, nový memberId). Historie zpráv leží zvlášť a zůstane.
        if (already != null && !store.delete(already.groupId)) return false
        val existing = GroupJoinStore.get(context, invite.groupIdHex, crypto)
        val sign: GroupIdentity.SignKeyPair
        val seal: GroupIdentity.SealKeyPair
        if (existing != null) {
            sign = existing.first; seal = existing.second
        } else {
            sign = GroupIdentity.generateSignKeyPair()
            seal = GroupIdentity.generateSealKeyPair()
            // Klíče ulož PŘED odesláním PUBKEYS — jinak by mohl BUNDLE dorazit dřív,
            // než mám čím ho adoptovat (a musel bych o join přijít).
            if (!GroupJoinStore.save(context, invite.groupIdHex, sign, seal, crypto)) return false
        }
        val pubkeys = GroupPubkeys(invite.groupIdHex, myDisplayName, sign.publicKeyBase64, seal.publicKeyBase64)
        val sent = RelaySync.sendGroupCtrl(context, adminContact, WireExt.GROUP_CTRL_PUBKEYS, GroupPubkeys.encode(pubkeys))
        if (sent) GroupInviteStore.remove(context, adminContact.id)
        return sent
    }

    /**
     * Admin přijal PUBKEYS od [fromContact]: přidá člena a rozešle BUNDLE VŠEM.
     * [allContacts] = snímek kontaktů pro routing balíků ostatním členům. Vrací
     * **true** = durabilně zpracováno (smí se ACK), **false** = zápis skupiny selhal
     * (nepotvrzovat, PUBKEYS přijde znovu).
     *
     * Idempotence: memberId je rezervovaný už z pozvánky, takže druhé doručení týchž
     * PUBKEYS buď najde kontakt už jako člena (→ znovu pošle jeho balík), nebo použije
     * TÝŽ rezervovaný memberId (žádný duplicitní člen). Nevyžádané PUBKEYS (kontakt
     * nebyl pozván) se zahodí — groupId je sice tajné, tohle je obrana do hloubky.
     */
    fun onPubkeysReceived(
        context: Context,
        fromContact: Contact,
        pubkeys: GroupPubkeys,
        allContacts: List<Contact>,
        crypto: StorageCrypto = KeystoreStorageCrypto,
    ): Boolean {
        val store = GroupStore(context, crypto)
        val group = store.getGroup(pubkeys.groupIdHex) ?: return true // neznámá skupina → zahodit
        if (!group.amIAdmin) return true                              // nejsem admin → zahodit

        // Už promotovaný člen (mám ho v mapě)? První BUNDLE se nejspíš ztratil → pošli ho
        // ZNOVU s JEHO memberId. Bez toho by nováček (bez uloženého Group) adoptoval balík
        // s assignedMemberId=null jako REMOVED a UŽ NIKDY se nepřipojil (nález auditu v3.2 #1).
        GroupAdminState.memberIdForContact(context, group.groupId, fromContact.id, crypto)?.let { memberId ->
            sendGroupBundle(context, fromContact, currentPayload(group, assignedMemberId = memberId), group)
            return true
        }
        // Musí být pozván (rezervovaný memberId), jinak nevyžádané → zahodit (ACK).
        val reservedId = GroupAdminState.pendingMemberId(context, group.groupId, fromContact.id, crypto) ?: return true

        // Zotavení z rozpadlého joinu: addMember dřív uspěl (M UŽ je v rosteru), ale promote /
        // doručení ne. Nepřidávej znovu (addMember by hodil kvůli duplicitnímu memberId) — jen
        // dokonči vazbu a pošli balík. Selhání promote NEPOTVRDÍ (přijde znovu) — nález v3.2 #2.
        if (group.members().any { it.memberIdHex == reservedId }) {
            if (!GroupAdminState.promote(context, group.groupId, fromContact.id, reservedId, crypto)) return false
            sendGroupBundle(context, fromContact, currentPayload(group, assignedMemberId = reservedId), group)
            return true
        }

        val spec = GroupAdmin.MemberSpec(pubkeys.displayName, pubkeys.ed25519PublicKeyBase64, pubkeys.sealPublicKeyBase64)
        val result = try {
            GroupAdmin.addMember(group, spec, forcedMemberId = reservedId)
        } catch (_: Exception) {
            return true // plno / duplicitní klíče / poškozený roster → zahodit
        }
        if (!store.upsert(result.adminGroup)) return false // durabilní zápis selhal → PUBKEYS přijde znovu
        // Vazba člen↔kontakt MUSÍ být durabilní: bez ní by se člen nedostal do routingu a při
        // další rotaci GS by desynchronizoval. Selhání NEPOTVRDÍ — zotaví ho větev výše.
        if (!GroupAdminState.promote(context, group.groupId, fromContact.id, reservedId, crypto)) return false
        GroupSystemEvents.recordRosterChange(context, group, result.adminGroup, crypto) // „X se připojil"
        distributeBundles(context, result, allContacts, newcomerId = reservedId, newcomerContact = fromContact, crypto = crypto)
        return true
    }

    /**
     * Admin odebere člena: rotuje GS a rozešle BUNDLE s NOVÝM GS zbývajícím (odebraný
     * na 1:1 kanál nedosáhne). [allContacts] pro routing. Vrací false při selhání
     * zápisu skupiny (změna se neprovede).
     */
    fun removeMember(
        context: Context,
        group: Group,
        memberIdHex: String,
        allContacts: List<Contact>,
        crypto: StorageCrypto = KeystoreStorageCrypto,
        notifyRemoved: Boolean = true,
    ): Boolean {
        if (!group.amIAdmin) return false
        val store = GroupStore(context, crypto)
        val current = store.getGroup(group.groupId) ?: group
        val result = try {
            GroupAdmin.removeMember(current, memberIdHex)
        } catch (_: Exception) {
            return false
        }
        // Kontakt odebíraného zjisti PŘED unbind (pak už vazba není).
        val removedContact = GroupAdminState.contactForMember(context, group.groupId, memberIdHex, crypto)
            ?.let { cid -> allContacts.firstOrNull { it.id == cid } }
        if (!store.upsert(result.adminGroup)) return false
        // Odebraný se to DOZVÍ (dřív mu skupina dál „žila" a jeho zprávy nikam nešly):
        // podepsaný roster nové epochy bez něj, BEZ nového GS. Best-effort.
        if (notifyRemoved && removedContact != null) {
            val notice = GroupRemoved(group.groupId, GroupEnd.REMOVED, result.rosterBytesBase64, result.rosterSigBase64)
            runCatching { RelaySync.sendGroupCtrl(context, removedContact, WireExt.GROUP_CTRL_REMOVED, GroupRemoved.encode(notice)) }
        }
        GroupAdminState.unbindMember(context, group.groupId, memberIdHex, crypto)
        GroupSystemEvents.recordRosterChange(context, group, result.adminGroup, crypto) // „X byl odebrán"
        distributeBundles(context, result, allContacts, newcomerId = null, newcomerContact = null, crypto = crypto)
        return true
    }

    /**
     * Opuštění skupiny ZE SÍTĚ (před smazáním lokální kopie):
     *  - člen pošle adminovi [GroupLeave] → admin ho odebere a ostatní to uvidí,
     *  - admin BEZ nástupce skupinu ZRUŠÍ: každý člen dostane [GroupRemoved] s důvodem
     *    [GroupEnd.DISBANDED] (bez admina by se členství už nikdy nedalo změnit).
     * Skončená skupina nic neposílá. Best-effort; vrací počet odeslaných oznámení.
     *
     * Admin s nástupcem ([successorId] = memberId jiného člena) skupinu NEruší, ale
     * PŘEDÁ: podepíše roster bez sebe s novým adminem a novým GS ([GroupAdmin.handover])
     * a balíky rozešle zbývajícím SVÝMI 1:1 kanály (jen on je má jistě ke všem).
     */
    fun leave(
        context: Context,
        group: Group,
        allContacts: List<Contact>,
        crypto: StorageCrypto = KeystoreStorageCrypto,
        successorId: String? = null,
    ): Int {
        val current = GroupStore(context, crypto).getGroup(group.groupId) ?: group
        if (current.isEnded) return 0
        val byId = allContacts.associateBy { it.id }
        fun contactOf(memberId: String) =
            GroupAdminState.contactForMember(context, current.groupId, memberId, crypto)?.let { byId[it] }
        if (!current.amIAdmin) {
            val admin = contactOf(current.adminMemberId) ?: return 0
            return if (runCatching {
                    RelaySync.sendGroupCtrl(context, admin, WireExt.GROUP_CTRL_LEAVE, GroupLeave.encode(GroupLeave(current.groupId)))
                }.getOrDefault(false)) 1 else 0
        }
        if (successorId != null && current.otherMembers().any { it.memberIdHex == successorId }) {
            val result = try { GroupAdmin.handover(current, successorId) } catch (_: Exception) { return 0 }
            var sent = 0
            for (b in result.bundles) {
                val c = contactOf(b.memberIdHex) ?: continue
                val bundle = GroupBundle(b.payload, result.rosterBytesBase64, result.rosterSigBase64)
                if (runCatching { RelaySync.sendGroupCtrl(context, c, WireExt.GROUP_CTRL_BUNDLE, GroupBundle.encode(bundle)) }.getOrDefault(false)) sent++
            }
            return sent
        }
        val (rb, rsig) = try { GroupAdmin.disbandRoster(current) } catch (_: Exception) { return 0 }
        val notice = GroupRemoved.encode(GroupRemoved(current.groupId, GroupEnd.DISBANDED, rb, rsig))
        var sent = 0
        for (m in current.otherMembers()) {
            val c = contactOf(m.memberIdHex) ?: continue
            if (runCatching { RelaySync.sendGroupCtrl(context, c, WireExt.GROUP_CTRL_REMOVED, notice) }.getOrDefault(false)) sent++
        }
        return sent
    }

    /**
     * NOVÝ admin (po předání): pošle [GroupLinkProbe] každému kontaktu, který ještě není
     * navázaný na člena této skupiny. Kdo je člen, odpoví ACKem a admin si zapíše vazbu
     * (bez ní by mu nešlo poslat balík). Vrací počet odeslaných dotazů.
     */
    fun probeLinks(context: Context, group: Group, allContacts: List<Contact>, crypto: StorageCrypto = KeystoreStorageCrypto): Int {
        if (!group.amIAdmin || group.isEnded) return 0
        val linked = GroupAdminState.memberContacts(context, group.groupId, crypto)
            .filterKeys { id -> group.otherMembers().any { it.memberIdHex == id } }.values.toSet()
        var sent = 0
        for (c in allContacts) {
            if (c.id in linked || c.keyBase64.isNullOrBlank()) continue
            val probe = GroupLinkProbe.encode(GroupLink.probe(group))
            if (runCatching { RelaySync.sendGroupCtrl(context, c, WireExt.GROUP_CTRL_LINK_PROBE, probe) }.getOrDefault(false)) sent++
        }
        return sent
    }

    // --- interní ---

    /** Rozešle balíky z [result] příslušným členům (kromě admina). Best-effort. */
    private fun distributeBundles(
        context: Context,
        result: GroupAdmin.Result,
        allContacts: List<Contact>,
        newcomerId: String?,
        newcomerContact: Contact?,
        crypto: StorageCrypto,
    ) {
        val byId = allContacts.associateBy { it.id }
        val groupId = result.adminGroup.groupId
        for (b in result.bundles) {
            val contact = if (b.memberIdHex == newcomerId) newcomerContact
            else GroupAdminState.contactForMember(context, groupId, b.memberIdHex, crypto)?.let { byId[it] }
            if (contact == null) continue // neznámý routing → přeskočit (member si vyžádá resend)
            val bundle = GroupBundle(b.payload, result.rosterBytesBase64, result.rosterSigBase64)
            RelaySync.sendGroupCtrl(context, contact, WireExt.GROUP_CTRL_BUNDLE, GroupBundle.encode(bundle))
        }
    }

    /** Pošle jednomu členovi balík s AKTUÁLNÍM stavem skupiny (pro idempotentní resend). */
    private fun sendGroupBundle(context: Context, contact: Contact, payload: GroupKeyPayload, group: Group) {
        val bundle = GroupBundle(payload, group.rosterBytesBase64, group.rosterSigBase64)
        RelaySync.sendGroupCtrl(context, contact, WireExt.GROUP_CTRL_BUNDLE, GroupBundle.encode(bundle))
    }

    /** Klíčový ukazatel na AKTUÁLNÍ GS/epochu skupiny (pro resend existujícímu členovi). */
    private fun currentPayload(group: Group, assignedMemberId: String?): GroupKeyPayload =
        GroupKeyPayload(
            group.groupId, group.groupEpoch, group.gsBase64,
            GroupCrypto.gsCommit(group.gsBase64, group.groupId, group.groupEpoch),
            group.adminPublicKeyBase64, assignedMemberId,
        )
}
