package com.jelenxp.cryptochat.chat

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Dohledání vazby člen↔kontakt pro NOVÉHO admina po předání správy.
 *
 * Roster zná jen `memberId`, ale balíky jdou přes 1:1 kanály — nový admin proto musí
 * zjistit, který jeho kontakt je který člen. Pošle každému kontaktu [GroupLinkProbe]:
 * náhodný `nonce` + značka `HMAC(groupId, nonce)` + svůj podpis. Kdo groupId nezná
 * (nečlen), značku nespočítá a dozví se jen „přišel dotaz" — ne že skupina existuje,
 * ani jaká. Člen odpoví [GroupLinkAck] podepsaným svým skupinovým klíčem; admin ho
 * ověří proti rosteru (cizí kontakt se za člena nevydá).
 *
 * Zbytkové riziko (zdokumentované): zlovolný ČLEN by mohl přeposlat cizí ACK a
 * přesměrovat si balíky jiného člena — dostal by ale jen GS, který už stejně zná.
 *
 * Čistá JVM logika (kromě podpisů přes [GroupIdentity]) — testuje se v `GroupHandoverTest`.
 */
object GroupLink {
    const val NONCE_BYTES = 16
    const val TAG_BYTES = 32
    private const val TAG_LABEL = "CryptoChat/group/link-tag/v1|"
    private const val PROBE_LABEL = "CryptoChat/group/link-probe/v1"
    private const val ACK_LABEL = "CryptoChat/group/link-ack/v1"

    private val random = SecureRandom()

    fun tag(groupIdHex: String, nonce: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(groupIdHex.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(TAG_LABEL.toByteArray(Charsets.US_ASCII) + nonce)
    }

    private fun probeData(groupIdHex: String, nonce: ByteArray) = groupIdHex.toByteArray(Charsets.UTF_8) + nonce
    private fun ackData(groupIdHex: String, memberIdHex: String) = "$groupIdHex|$memberIdHex".toByteArray(Charsets.UTF_8)

    /** Dotaz admina (čerstvý nonce pro každý kontakt — dotazy různým kontaktům nejdou spojit). */
    fun probe(group: Group): GroupLinkProbe {
        val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val sig = GroupIdentity.sign(group.mySignPrivateKeyBase64, PROBE_LABEL, probeData(group.groupId, nonce))
        return GroupLinkProbe(nonce, tag(group.groupId, nonce), sig)
    }

    /** Patří dotaz ke skupině [groupIdHex]? (konstantní čas) */
    fun matches(groupIdHex: String, p: GroupLinkProbe): Boolean = MessageDigest.isEqual(tag(groupIdHex, p.nonce), p.tag)

    /** Podepsal dotaz můj PINNUTÝ admin? (jen pak smí člen zapsat adminovu vazbu) */
    fun verifyProbe(group: Group, p: GroupLinkProbe): Boolean = matches(group.groupId, p) &&
        GroupIdentity.verify(group.adminPublicKeyBase64, PROBE_LABEL, probeData(group.groupId, p.nonce), p.signatureBase64)

    fun ack(group: Group): GroupLinkAck =
        GroupLinkAck(group.groupId, group.myMemberId, GroupIdentity.sign(group.mySignPrivateKeyBase64, ACK_LABEL, ackData(group.groupId, group.myMemberId)))

    /** Admin: je ACK od ŽIVÉHO člena rosteru (ne ode mě) a podepsaný jeho klíčem? */
    fun verifyAck(group: Group, a: GroupLinkAck): Boolean {
        if (a.groupIdHex != group.groupId || a.memberIdHex == group.myMemberId) return false
        val key = group.memberSignKey(a.memberIdHex) ?: return false
        return GroupIdentity.verify(key, ACK_LABEL, ackData(a.groupIdHex, a.memberIdHex), a.signatureBase64)
    }
}

/** Dotaz nového admina „jsi v mé skupině?" — `[16B nonce][32B značka][podpis base64 UTF-8]`. */
class GroupLinkProbe(val nonce: ByteArray, val tag: ByteArray, val signatureBase64: String) {
    companion object {
        private const val MAX_SIG_CHARS = 200

        fun encode(p: GroupLinkProbe): ByteArray = p.nonce + p.tag + p.signatureBase64.toByteArray(Charsets.US_ASCII)

        fun decode(b: ByteArray): GroupLinkProbe? {
            val head = GroupLink.NONCE_BYTES + GroupLink.TAG_BYTES
            if (b.size <= head || b.size > head + MAX_SIG_CHARS) return null
            return GroupLinkProbe(
                b.copyOfRange(0, GroupLink.NONCE_BYTES), b.copyOfRange(GroupLink.NONCE_BYTES, head),
                String(b, head, b.size - head, Charsets.US_ASCII),
            )
        }
    }
}

/** Odpověď člena: `groupId`, `memberId`, podpis (vše `writeUTF`). */
data class GroupLinkAck(val groupIdHex: String, val memberIdHex: String, val signatureBase64: String) {
    companion object {
        fun encode(a: GroupLinkAck): ByteArray = ByteArrayOutputStream().also { bo ->
            DataOutputStream(bo).use { it.writeUTF(a.groupIdHex); it.writeUTF(a.memberIdHex); it.writeUTF(a.signatureBase64) }
        }.toByteArray()

        fun decode(b: ByteArray): GroupLinkAck? = try {
            val inp = DataInputStream(ByteArrayInputStream(b))
            val a = GroupLinkAck(inp.readUTF(), inp.readUTF(), inp.readUTF())
            if (inp.available() != 0 || a.groupIdHex.isEmpty() || a.memberIdHex.isEmpty() || a.signatureBase64.isEmpty()) null else a
        } catch (_: Exception) {
            null
        }
    }
}
