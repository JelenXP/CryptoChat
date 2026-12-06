package com.jelenxp.cryptochat.chat

import com.jelenxp.cryptochat.crypto.Base64Util
import java.security.SecureRandom

/**
 * Operace ADMINA nad členstvím (jediná autorita, viz `GROUP_CHAT_PLAN.md` D2).
 * Produkuje **podepsaný roster** + **klíčové balíky** ([GroupKeyPayload]) k doručení
 * členům; samotné doručení (1:1 pro GS, group kanál pro roster) je věc fáze 6.
 *
 * Invarianty:
 *  - **Přidání NErotuje GS** (jen bump epochy + nový roster); existující členové jen
 *    adoptují roster, GS už mají. Nováček dostane balík s AKTUÁLNÍM GS.
 *  - **Odebrání ROTUJE GS** (nový GS, bump epochy); zbývající dostanou balík s NOVÝM
 *    GS přes 1:1 (odebraný na něj nedosáhne). memberId se NErecyklují.
 *  - Roster vždy nese `gsCommit(GS, groupId, epoch)`, čímž je GS svázán s podpisem admina.
 */
object GroupAdmin {

    /** Veřejné klíče člena získané při join handshake (přes 1:1). */
    data class MemberSpec(val displayName: String, val ed25519PublicKeyBase64: String, val sealPublicKeyBase64: String)

    /** Klíčový balík pro jednoho člena (payload = GS ukazatel; roster je společný ve výsledku). */
    data class Bundle(val memberIdHex: String, val payload: GroupKeyPayload)

    data class Result(
        val adminGroup: Group,
        val rosterBytesBase64: String,
        val rosterSigBase64: String,
        /** Komu poslat GS balík (u create: všem; u add: nováčkovi; u remove: zbývajícím). */
        val bundles: List<Bundle>,
    )

    private fun randomGs(): String = Base64Util.encode(ByteArray(32).also { SecureRandom().nextBytes(it) })

    private fun freshMemberId(used: Set<String>): String {
        var id = GroupCrypto.randomMemberId()
        while (id in used) id = GroupCrypto.randomMemberId()
        return id
    }

    /** Vytvoří skupinu. Admin si vygeneruje vlastní Ed25519+ML-KEM klíče. */
    fun create(groupName: String, adminName: String, initialMembers: List<MemberSpec>): Result {
        require(initialMembers.size + 1 <= GroupRoster.MAX_GROUP_MEMBERS) { "Skupina má strop ${GroupRoster.MAX_GROUP_MEMBERS} členů." }
        // Klíče členů musí být navzájem různé (jinak by roster neprošel validací u příjemců, #4).
        run {
            val ed = HashSet<String>(); val seal = HashSet<String>()
            for (m in initialMembers) require(ed.add(m.ed25519PublicKeyBase64) && seal.add(m.sealPublicKeyBase64)) { "Duplicitní klíče členů." }
        }
        val groupId = GroupCrypto.randomGroupId()
        val gs = randomGs()
        val epoch = 0L
        val adminSign = GroupIdentity.generateSignKeyPair()
        val adminSeal = GroupIdentity.generateSealKeyPair()
        val adminId = GroupCrypto.randomMemberId()

        val used = HashSet<String>().apply { add(adminId) }
        val members = ArrayList<GroupRoster.Member>()
        members.add(GroupRoster.Member(adminId, adminName, adminSign.publicKeyBase64, adminSeal.publicKeyBase64))
        val assigned = ArrayList<Pair<String, MemberSpec>>()
        for (m in initialMembers) {
            val id = freshMemberId(used); used.add(id)
            members.add(GroupRoster.Member(id, m.displayName, m.ed25519PublicKeyBase64, m.sealPublicKeyBase64))
            assigned.add(id to m)
        }

        val roster = GroupRoster.Roster(groupId, epoch, groupName, adminId, GroupCrypto.gsCommit(gs, groupId, epoch), members)
        val rb = Base64Util.encode(GroupRoster.encode(roster))
        val rsig = GroupRoster.sign(roster, adminSign.privateKeyBase64)

        val adminGroup = Group(
            groupId = groupId, name = groupName, avatarPath = null, groupEpoch = epoch, gsBase64 = gs,
            rosterBytesBase64 = rb, rosterSigBase64 = rsig, adminPublicKeyBase64 = adminSign.publicKeyBase64,
            myMemberId = adminId, adminMemberId = adminId, amIAdmin = true,
            mySignPrivateKeyBase64 = adminSign.privateKeyBase64, mySignPublicKeyBase64 = adminSign.publicKeyBase64,
            mySealPrivateKeyBase64 = adminSeal.privateKeyBase64, mySealPublicKeyBase64 = adminSeal.publicKeyBase64,
            usedMemberIds = used,
        )
        val bundles = assigned.map { (id, _) -> Bundle(id, payload(groupId, epoch, gs, adminSign.publicKeyBase64, id)) }
        return Result(adminGroup, rb, rsig, bundles)
    }

    /**
     * Přidá člena BEZ rotace GS (bump epochy + nový roster). Balík dostane jen nováček.
     * [forcedMemberId] (volitelně) vnutí konkrétní memberId místo náhodného - používá
     * se pro IDEMPOTENCI joinu: admin rezervuje memberId už při pozvánce
     * ([GroupAdminState.reserveInvite]), takže opětovné doručení týchž PUBKEYS
     * nevytvoří druhého člena. Musí být čerstvý (mimo aktuální roster).
     */
    fun addMember(group: Group, newMember: MemberSpec, forcedMemberId: String? = null): Result {
        require(group.amIAdmin) { "Členství smí měnit jen admin." }
        val roster = group.roster() ?: error("Poškozený roster.")
        require(roster.members.size + 1 <= GroupRoster.MAX_GROUP_MEMBERS) { "Skupina má strop ${GroupRoster.MAX_GROUP_MEMBERS} členů." }
        // Duplicitní klíče by roster učinily nevalidním (dedup) → odmítne ho každý příjemce (#4).
        require(roster.members.none { it.ed25519PublicKeyBase64 == newMember.ed25519PublicKeyBase64 || it.sealPublicKeyBase64 == newMember.sealPublicKeyBase64 }) {
            "Člen s těmito klíči už ve skupině je."
        }
        val newEpoch = group.groupEpoch + 1
        val newId = forcedMemberId ?: freshMemberId(group.usedMemberIds)
        require(roster.members.none { it.memberIdHex == newId }) { "memberId už ve skupině je." }
        val members = roster.members + GroupRoster.Member(newId, newMember.displayName, newMember.ed25519PublicKeyBase64, newMember.sealPublicKeyBase64)
        val newRoster = roster.copy(groupEpoch = newEpoch, gsCommit = GroupCrypto.gsCommit(group.gsBase64, group.groupId, newEpoch), members = members)
        val rb = Base64Util.encode(GroupRoster.encode(newRoster))
        val rsig = GroupRoster.sign(newRoster, group.mySignPrivateKeyBase64)
        val newGroup = group.copy(groupEpoch = newEpoch, rosterBytesBase64 = rb, rosterSigBase64 = rsig, usedMemberIds = group.usedMemberIds + newId)
        // Bundle jde všem členům (kromě admina) přes 1:1 — GS se nerotuje, jen se
        // roznese nový roster. Nováček dostane přidělený memberId, existující null
        // (použijí svoje uložené). Doručení uniformní přes applyBundle (žádný gossip).
        val bundles = newRoster.members.filter { it.memberIdHex != group.myMemberId }.map { m ->
            Bundle(m.memberIdHex, payload(group.groupId, newEpoch, group.gsBase64, group.mySignPublicKeyBase64, if (m.memberIdHex == newId) newId else null))
        }
        return Result(newGroup, rb, rsig, bundles)
    }

    /** Odebere člena S rotací GS (nový GS, bump epochy). Balík s NOVÝM GS dostanou zbývající. */
    fun removeMember(group: Group, memberIdToRemove: String): Result {
        require(group.amIAdmin) { "Členství smí měnit jen admin." }
        require(memberIdToRemove != group.myMemberId) { "Admin nemůže odebrat sám sebe." }
        val roster = group.roster() ?: error("Poškozený roster.")
        val remaining = roster.members.filter { it.memberIdHex != memberIdToRemove }
        require(remaining.size < roster.members.size) { "Člen ve skupině není." }
        val newEpoch = group.groupEpoch + 1
        val newGs = randomGs()
        val newRoster = roster.copy(groupEpoch = newEpoch, gsCommit = GroupCrypto.gsCommit(newGs, group.groupId, newEpoch), members = remaining)
        val rb = Base64Util.encode(GroupRoster.encode(newRoster))
        val rsig = GroupRoster.sign(newRoster, group.mySignPrivateKeyBase64)
        // GS rotuje; usedMemberIds se NEZMENŠUJE (odebrané memberId se nerecykluje).
        val newGroup = group.copy(groupEpoch = newEpoch, gsBase64 = newGs, rosterBytesBase64 = rb, rosterSigBase64 = rsig)
        val bundles = remaining.filter { it.memberIdHex != group.myMemberId }
            .map { Bundle(it.memberIdHex, payload(group.groupId, newEpoch, newGs, group.mySignPublicKeyBase64, null)) }
        return Result(newGroup, rb, rsig, bundles)
    }

    /**
     * PŘEDÁNÍ správy a odchod admina: nový roster (epocha +1) BEZ mě, `adminMemberId`
     * = [successorId], s NOVÝM GS (odcházející ho znát nesmí — jako u odebrání).
     * Podepisuji ho JÁ (starý admin) — členové ho ověří proti pinnutému klíči starého
     * admina a teprve z tohoto podepsaného rosteru převezmou nový pin (řetěz důvěry,
     * viz [GroupControl.applyBundle]). Balíky (s klíčem NOVÉHO admina) dostanou všichni
     * zbývající přes MOJE 1:1 kanály — jen starý admin má jistě kanál ke všem.
     */
    fun handover(group: Group, successorId: String): Result {
        require(group.amIAdmin) { "Správu smí předat jen admin." }
        require(successorId != group.myMemberId) { "Správu nelze předat sám sobě." }
        val roster = group.roster() ?: error("Poškozený roster.")
        val successor = roster.members.firstOrNull { it.memberIdHex == successorId } ?: error("Nástupce ve skupině není.")
        val remaining = roster.members.filter { it.memberIdHex != group.myMemberId }
        val newEpoch = group.groupEpoch + 1
        val newGs = randomGs()
        val newRoster = roster.copy(
            groupEpoch = newEpoch, adminMemberIdHex = successorId,
            gsCommit = GroupCrypto.gsCommit(newGs, group.groupId, newEpoch), members = remaining,
        )
        val rb = Base64Util.encode(GroupRoster.encode(newRoster))
        val rsig = GroupRoster.sign(newRoster, group.mySignPrivateKeyBase64)
        val newGroup = group.copy(
            groupEpoch = newEpoch, gsBase64 = newGs, rosterBytesBase64 = rb, rosterSigBase64 = rsig,
            adminMemberId = successorId, adminPublicKeyBase64 = successor.ed25519PublicKeyBase64, amIAdmin = false,
        )
        val bundles = remaining.map { Bundle(it.memberIdHex, payload(group.groupId, newEpoch, newGs, successor.ed25519PublicKeyBase64, null)) }
        return Result(newGroup, rb, rsig, bundles)
    }

    /**
     * Podepsaný roster pro ZRUŠENÍ skupiny: nová epocha, jen admin, závazek na čerstvý
     * (nikomu neposlaný) GS. Členové ho dostanou v [GroupRemoved] jako důkaz, že je
     * skupina od admina zrušená. Vrací (rosterBytesBase64, rosterSigBase64).
     */
    fun disbandRoster(group: Group): Pair<String, String> {
        require(group.amIAdmin) { "Zrušit skupinu smí jen admin." }
        val roster = group.roster() ?: error("Poškozený roster.")
        val newEpoch = group.groupEpoch + 1
        val onlyMe = roster.members.filter { it.memberIdHex == group.myMemberId }
        val newRoster = roster.copy(groupEpoch = newEpoch, gsCommit = GroupCrypto.gsCommit(randomGs(), group.groupId, newEpoch), members = onlyMe)
        val rb = Base64Util.encode(GroupRoster.encode(newRoster))
        return rb to GroupRoster.sign(newRoster, group.mySignPrivateKeyBase64)
    }

    private fun payload(groupId: String, epoch: Long, gs: String, adminPub: String, assignedMemberId: String?) =
        GroupKeyPayload(groupId, epoch, gs, GroupCrypto.gsCommit(gs, groupId, epoch), adminPub, assignedMemberId)
}
