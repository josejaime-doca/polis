package net.polis.core

/**
 * Grafo acíclico dirigido de transacciones (tipo tangle de IOTA).
 * Las transacciones cuyos padres aún no han llegado esperan en [pending].
 * No es seguro para hilos: el nodo lo protege con un Mutex.
 */
class Tangle {
    companion object {
        const val MAX_PARENTS = 4
        const val TIP_PARENTS = 2
        private const val MAX_PENDING = 5000
    }

    sealed class AddResult {
        data class Added(val ids: List<String>) : AddResult()
        data object Duplicate : AddResult()
        data object Invalid : AddResult()
        data class MissingParents(val missing: List<String>) : AddResult()
    }

    private val txs = LinkedHashMap<String, Tx>()
    private val children = HashMap<String, MutableSet<String>>()
    private val pending = HashMap<String, Tx>()

    val size: Int get() = txs.size
    operator fun contains(id: String) = id in txs
    operator fun get(id: String): Tx? = txs[id]
    fun all(): Collection<Tx> = txs.values
    fun ids(): Set<String> = txs.keys

    fun add(tx: Tx, validate: Boolean = true): AddResult {
        val id = tx.id()
        if (id in txs) return AddResult.Duplicate
        if (validate && !tx.isStructurallyValid()) return AddResult.Invalid
        val missing = tx.parents.filter { it !in txs }
        if (missing.isNotEmpty()) {
            if (pending.size < MAX_PENDING) pending[id] = tx
            return AddResult.MissingParents(missing.filter { it !in pending })
        }
        val added = ArrayList<String>()
        insert(id, tx)
        added += id
        // Inserta en cascada las pendientes que ya tienen todos sus padres.
        var progress = true
        while (progress && pending.isNotEmpty()) {
            progress = false
            val ready = pending.entries.filter { (_, p) -> p.parents.all { it in txs } }
            for ((pid, p) in ready) {
                pending.remove(pid)
                insert(pid, p)
                added += pid
                progress = true
            }
        }
        return AddResult.Added(added)
    }

    private fun insert(id: String, tx: Tx) {
        txs[id] = tx
        for (p in tx.parents) children.getOrPut(p) { HashSet() }.add(id)
    }

    /** Transacciones sin hijos: las que una nueva transacción debe aprobar. */
    fun tips(): List<String> = txs.keys.filter { children[it].isNullOrEmpty() }

    /** Elige padres para una transacción nueva entre las puntas más recientes. */
    fun selectParents(): List<String> {
        val tips = tips().sortedByDescending { txs[it]!!.time }
        if (tips.size <= TIP_PARENTS) return tips
        return (listOf(tips.first()) + tips.drop(1).shuffled().take(TIP_PARENTS - 1))
    }

    /**
     * Orden total determinista compatible con el grafo (los padres siempre antes),
     * desempatando por tiempo e id. Todos los nodos con el mismo grafo obtienen el mismo orden.
     */
    fun ordered(): List<Pair<String, Tx>> {
        val indegree = HashMap<String, Int>()
        for ((id, tx) in txs) indegree[id] = tx.parents.size
        // Frontera ordenada de mayor a menor: el siguiente es siempre el último.
        val ready = ArrayList<Pair<Long, String>>()
        val cmp = compareByDescending<Pair<Long, String>> { it.first }.thenByDescending { it.second }
        fun push(e: Pair<Long, String>) {
            var i = ready.binarySearch(e, cmp)
            if (i < 0) i = -i - 1
            ready.add(i, e)
        }
        for ((id, d) in indegree) if (d == 0) push(txs[id]!!.time to id)
        val out = ArrayList<Pair<String, Tx>>(txs.size)
        while (ready.isNotEmpty()) {
            val id = ready.removeAt(ready.size - 1).second
            out += id to txs[id]!!
            for (c in children[id].orEmpty()) {
                val d = indegree[c]!! - 1
                indegree[c] = d
                if (d == 0) push(txs[c]!!.time to c)
            }
        }
        return out
    }
}
