package com.anxdroid.tombonotes.domain

/**
 * Merge a tre vie riga per riga (diff3) per la modifica contemporanea della stessa nota.
 *
 * - base:   ultima versione comune (quella da cui entrambi i dispositivi sono partiti)
 * - local:  versione nell'editor di questo dispositivo
 * - remote: versione appena arrivata dal server (salvata da un altro dispositivo)
 *
 * Le modifiche su righe diverse si fondono senza intervento. Se entrambi cambiano la stessa
 * zona in modo diverso, nessun testo viene perso: si tengono le righe locali seguite da quelle
 * remote ([MergeResult.conflicts] > 0 per segnalarlo all'utente).
 */
object TextMerge {

    data class MergeResult(val text: String, val conflicts: Int)

    fun merge3(base: String, local: String, remote: String): MergeResult {
        if (local == remote) return MergeResult(local, 0)
        if (local == base) return MergeResult(remote, 0)
        if (remote == base) return MergeResult(local, 0)

        val b = base.split('\n')
        val l = local.split('\n')
        val r = remote.split('\n')
        val ml = matchMap(b, l) // indice base -> indice local (righe invariate)
        val mr = matchMap(b, r)

        val out = ArrayList<String>()
        var conflicts = 0
        var ib = 0; var il = 0; var ir = 0
        while (true) {
            // Prossima riga di base presente invariata in entrambe le versioni (punto di sincronia).
            var sync = ib
            while (sync < b.size && !(ml.containsKey(sync) && mr.containsKey(sync) && ml[sync]!! >= il && mr[sync]!! >= ir)) sync++
            val endL = if (sync < b.size) ml[sync]!! else l.size
            val endR = if (sync < b.size) mr[sync]!! else r.size

            val chunkB = b.subList(ib, sync)
            val chunkL = l.subList(il, endL)
            val chunkR = r.subList(ir, endR)
            when {
                chunkL == chunkR -> out += chunkL
                chunkL == chunkB -> out += chunkR
                chunkR == chunkB -> out += chunkL
                else -> { // modifica concorrente della stessa zona: tieni entrambe, senza duplicati
                    conflicts++
                    out += chunkL
                    out += chunkR.filterNot { it in chunkL }
                }
            }
            if (sync >= b.size) break
            out += b[sync]
            ib = sync + 1; il = endL + 1; ir = endR + 1
        }
        return MergeResult(out.joinToString("\n"), conflicts)
    }

    /** Allineamento LCS tra due liste di righe: mappa indice in [a] -> indice in [b]. */
    private fun matchMap(a: List<String>, b: List<String>): Map<Int, Int> {
        val n = a.size; val m = b.size
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) {
            dp[i][j] = if (a[i] == b[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
        }
        val map = HashMap<Int, Int>()
        var i = 0; var j = 0
        while (i < n && j < m) {
            when {
                a[i] == b[j] -> { map[i] = j; i++; j++ }
                dp[i + 1][j] >= dp[i][j + 1] -> i++
                else -> j++
            }
        }
        return map
    }
}
