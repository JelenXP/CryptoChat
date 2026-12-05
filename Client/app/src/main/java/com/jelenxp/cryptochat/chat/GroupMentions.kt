package com.jelenxp.cryptochat.chat

/**
 * @zmínky ve skupinách — čistá logika (pravidlo 2). Zmínka je obyčejný text „@Jméno"
 * ve zprávě, takže nepotřebuje změnu protokolu a starší verze ji prostě zobrazí jako
 * text. Rozpoznává se proti ZNÁMÝM jménům členů (jméno smí obsahovat mezery), delší
 * jméno má přednost („@Jan Novák" před „@Jan").
 */
object GroupMentions {

    /** Nejdelší dotaz za „@", pro který ještě našeptáváme (pak je to spíš e-mail / text). */
    const val MAX_QUERY = 30

    /**
     * Rozepsaná zmínka na KONCI vstupu: text za posledním „@", když „@" stojí na začátku
     * nebo za mezerou a za ním není nový řádek. Null = nenašeptávat. Prázdný řetězec =
     * právě napsané „@" (nabídni všechny).
     */
    fun pendingQuery(input: String): String? {
        val at = input.lastIndexOf('@')
        if (at < 0) return null
        if (at > 0 && !input[at - 1].isWhitespace()) return null // e-mail apod.
        val q = input.substring(at + 1)
        if (q.length > MAX_QUERY || q.contains('\n')) return null
        return q
    }

    /** Návrhy jmen pro [query] (začíná na / obsahuje slovo začínající na dotaz), bez duplicit. */
    fun suggestions(query: String, names: Collection<String>, limit: Int = 5): List<String> {
        val q = query.trim()
        return names.filter { it.isNotBlank() }.distinct()
            .filter { n -> q.isEmpty() || n.startsWith(q, ignoreCase = true) || n.split(' ').any { it.startsWith(q, ignoreCase = true) } }
            .sortedWith(compareBy({ !it.startsWith(q, ignoreCase = true) }, { it.lowercase() }))
            .take(limit)
    }

    /** Nahradí rozepsanou zmínku na konci vstupu hotovou „@[name] ". Bez rozepsané zmínky vrátí vstup beze změny. */
    fun complete(input: String, name: String): String {
        if (pendingQuery(input) == null) return input
        return input.substring(0, input.lastIndexOf('@')) + "@" + name + " "
    }

    /**
     * Rozsahy zmínek „@jméno" v [text] pro známá [names] (bez ohledu na velikost písmen).
     * „@" musí stát na začátku nebo za ne-písmenem/číslicí a za jménem nesmí pokračovat
     * písmeno/číslice („@Janička" není zmínka Jana). Rozsahy se nepřekrývají.
     */
    fun find(text: String, names: Collection<String>): List<IntRange> {
        val sorted = names.filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
        if (sorted.isEmpty() || !text.contains('@')) return emptyList()
        val out = ArrayList<IntRange>()
        var i = 0
        while (i < text.length) {
            if (text[i] == '@' && (i == 0 || !text[i - 1].isLetterOrDigit())) {
                val hit = sorted.firstOrNull { n ->
                    text.regionMatches(i + 1, n, 0, n.length, ignoreCase = true) &&
                        (i + 1 + n.length == text.length || !text[i + 1 + n.length].isLetterOrDigit())
                }
                if (hit != null) {
                    out.add(i..(i + hit.length))
                    i += hit.length + 1
                    continue
                }
            }
            i++
        }
        return out
    }

    /** Zmiňuje [text] mě (některé z mých jmen)? Pro notifikaci i ve ztlumené skupině. */
    fun mentionsMe(text: String, myNames: Collection<String>): Boolean = find(text, myNames).isNotEmpty()
}
