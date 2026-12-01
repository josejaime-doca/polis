package net.polis.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

data class PeerInfo(val peerId: String, val handle: String, val address: String)

/** Archivo elegido por el usuario para adjuntar. */
class LocalFile(val name: String, val mime: String, val bytes: ByteArray)

data class NodeState(
    val ready: Boolean = false,
    val identity: Identity? = null,
    val registry: Registry = Registry(emptyMap(), emptyMap(), emptyMap(), emptyMap()),
    /** Organizaciones cuyas claves tenemos (somos o fuimos miembros). */
    val orgs: Map<String, OrgView> = emptyMap(),
    /** Solicitudes de ingreso aún sin aceptar: orgId -> nombre. */
    val pendingRequests: Map<String, String> = emptyMap(),
    val peers: List<PeerInfo> = emptyList(),
    val knownAddresses: List<String> = emptyList(),
    val localAddresses: List<String> = emptyList(),
    val txCount: Int = 0,
    val chunkVersion: Int = 0,
) {
    val me: String? get() = identity?.signPub
}

/**
 * Nodo Polis: mantiene el tangle local, aplica las acciones del usuario publicando
 * transacciones firmadas y se sincroniza con los demás nodos sin ningún servidor.
 */
class PolisNode(
    private val storage: Storage,
    private val transport: Transport,
    private val discovery: Discovery?,
    private val scope: CoroutineScope,
) {
    companion object {
        private const val MAX_CHANNELS = 16
        private const val GOSSIP_INTERVAL_MS = 15_000L
        private const val CHUNK_RETRY_MS = 30_000L
    }

    private val mutex = Mutex()
    private val tangle = Tangle()
    private var identity: Identity? = null

    private val channelsLock = Mutex()
    private val channels = LinkedHashMap<String, SecureChannel>()
    private val knownAddresses = LinkedHashSet<String>()
    private val dialing = HashSet<String>()
    private val chunkRequests = HashMap<String, Long>()
    private var networkJob: Job? = null

    private val _state = MutableStateFlow(NodeState())
    val state: StateFlow<NodeState> = _state.asStateFlow()

    // ------------------------------------------------------------------ arranque

    fun start() {
        scope.launch(Dispatchers.Default) {
            mutex.withLock {
                identity = storage.loadIdentity()?.let { runCatching { PolisJson.decodeFromString(Identity.serializer(), it) }.getOrNull() }
                for (w in storage.loadTxs()) Tx.parse(w)?.let { tangle.add(it, validate = false) }
                knownAddresses += storage.loadPeers()
            }
            recompute()
            if (identity != null) startNetwork()
        }
    }

    fun stop() {
        networkJob?.cancel()
        transport.stop()
        discovery?.stop()
        scope.launch { channelsLock.withLock { channels.values.forEach { it.close() }; channels.clear() } }
    }

    private fun startNetwork() {
        if (networkJob != null) return
        val me = identity ?: return
        networkJob = scope.launch(Dispatchers.Default) {
            launch { runCatching { transport.listen { conn -> handleConnection(conn, initiator = false) } } }
            discovery?.let { d ->
                launch {
                    runCatching {
                        d.run(me.signPub, transport.port) { addr, peerId ->
                            scope.launch { if (!isConnected(peerId)) dial(addr) }
                        }
                    }
                }
            }
            while (true) {
                _state.update { it.copy(localAddresses = transport.localAddresses().map { a -> a.toString() }) }
                val tips = mutex.withLock { tangle.tips() }
                broadcast(Wire.Tips(tips))
                requestMissingChunks()
                val connectedCount = channelsLock.withLock { channels.size }
                if (connectedCount < MAX_CHANNELS) {
                    val candidates = mutex.withLock { knownAddresses.toList() }
                    for (a in candidates.shuffled().take(4)) PeerAddress.parse(a)?.let { launch { dial(it) } }
                }
                delay(GOSSIP_INTERVAL_MS)
            }
        }
    }

    // ------------------------------------------------------------------ identidad

    suspend fun createIdentity(handle: String) {
        val h = Names.normalizeHandle(handle)
        require(Names.isValidHandle(h)) { "El @usuario debe tener entre 3 y 24 caracteres: letras, números o _" }
        require(h !in state.value.registry.handles) { "@$h ya está en uso" }
        val id = Identity.create(h)
        mutex.withLock { identity = id; saveIdentity() }
        publish(KeyPair(id.signPriv.unb64(), id.signPub.unb64()), TxKind.USER,
            PolisJson.encodeToString(RegisterUser.serializer(), RegisterUser(h, id.boxPub)))
        startNetwork()
    }

    private fun saveIdentity() {
        identity?.let { storage.saveIdentity(PolisJson.encodeToString(Identity.serializer(), it)) }
    }

    private fun requireIdentity(): Identity = identity ?: error("Primero crea tu @usuario")

    private suspend fun pseudonym(orgId: String): KeyPair = mutex.withLock {
        val (updated, kp) = requireIdentity().pseudonymFor(orgId)
        if (updated !== identity) { identity = updated; saveIdentity() }
        kp
    }

    // ------------------------------------------------------------------ organizaciones

    suspend fun createOrg(name: String, description: String, roles: List<Role> = RolePresets.political) {
        val n = Names.normalizeOrg(name)
        require(Names.isValidOrg(n)) { "El #nombre debe tener entre 3 y 32 caracteres: letras, números, - o _" }
        require(n !in state.value.registry.orgNames) { "#$n ya existe" }
        val me = requireIdentity()
        val orgId = Crypto.randomBytes(16).hex()
        val orgBox = Crypto.x25519KeyPair()
        val key0 = Crypto.randomBytes(32).b64()
        val keys = OrgKeys(orgBox.private.b64(), orgBox.public.b64(), mapOf(0 to listOf(key0)))
        mutex.withLock { identity = requireIdentity().withOrgKeys(orgId, keys); saveIdentity() }
        val p = pseudonym(orgId)
        publish(p, TxKind.ORG, PolisJson.encodeToString(CreateOrg.serializer(), CreateOrg(orgId, n, orgBox.public.b64())))
        publishGrant(orgId, 0, listOf(me.boxPub))
        sendAction(orgId, OrgAction.Found(description.take(2000), roles, roles.maxBy { it.rank }.id))
    }

    /** Une a una organización a partir de un código de invitación: añade sus nodos y pide el ingreso. */
    suspend fun acceptInvite(code: String, note: String) {
        val invite = InviteCode.decode(code) ?: error("Código de invitación no válido")
        mutex.withLock {
            invite.peers.forEach { knownAddresses += it }
            storage.savePeers(knownAddresses.toList())
        }
        invite.peers.mapNotNull { PeerAddress.parse(it) }.forEach { a -> scope.launch { dial(a) } }
        requestJoin(invite.orgId, invite.name, invite.orgBoxPub, note)
    }

    suspend fun requestJoin(orgId: String, name: String, orgBoxPub: String, note: String) {
        val me = requireIdentity()
        if (state.value.orgs[orgId]?.isMember(me.signPub) == true) error("Ya eres miembro de #$name")
        val p = pseudonym(orgId)
        val inner = JoinInner(me.signPub, me.boxPub, me.handle, p.public.b64(), note.take(500))
        val signed = inner.copy(sig = me.sign(inner.signingBytes(orgId)))
        val sealed = SealedBox.seal(orgBoxPub.unb64(), PolisJson.encodeToString(JoinInner.serializer(), signed).utf8())
        mutex.withLock { identity = requireIdentity().let { it.copy(requested = it.requested + (orgId to name)) }; saveIdentity() }
        publish(p, TxKind.JOIN, PolisJson.encodeToString(JoinRequest.serializer(), JoinRequest(orgId, sealed.b64())))
    }

    suspend fun approveJoin(orgId: String, join: JoinView, roleId: String) {
        val org = orgOrFail(orgId)
        sendAction(orgId, OrgAction.AddMember(join.identity, join.boxPub, roleId))
        publishGrant(orgId, org.currentEpoch, listOf(join.boxPub))
    }

    suspend fun setRole(orgId: String, member: String, roleId: String) = sendAction(orgId, OrgAction.SetRole(member, roleId))

    suspend fun setAdmin(orgId: String, member: String, admin: Boolean) = sendAction(orgId, OrgAction.SetAdmin(member, admin))

    suspend fun defineRole(orgId: String, role: Role) = sendAction(orgId, OrgAction.DefineRole(role))

    /** Expulsa a un miembro y rota la clave: lo publicado desde ahora ya no podrá leerlo. */
    suspend fun removeMember(orgId: String, member: String) {
        sendAction(orgId, OrgAction.RemoveMember(member))
        recompute()
        val org = orgOrFail(orgId)
        if (org.isMember(member)) error("No tienes permiso para expulsar a este miembro")
        val newEpoch = org.currentEpoch + 1
        mutex.withLock {
            val id = requireIdentity()
            val k = id.orgKeys[orgId] ?: error("Sin claves de la organización")
            identity = id.withOrgKeys(orgId, k.copy(keys = mapOf(newEpoch to listOf(Crypto.randomBytes(32).b64()))))
            saveIdentity()
        }
        publishGrant(orgId, newEpoch, org.members.values.map { it.boxPub }.filter { it.isNotBlank() })
    }

    suspend fun leave(orgId: String) = sendAction(orgId, OrgAction.RemoveMember(requireIdentity().signPub))

    // ------------------------------------------------------------------ mesas de debate

    suspend fun createDebate(orgId: String, title: String, description: String) {
        require(title.isNotBlank()) { "La mesa necesita un título" }
        sendAction(orgId, OrgAction.CreateDebate(Crypto.randomBytes(12).hex(), title.trim(), description.trim()))
    }

    suspend fun closeDebate(orgId: String, debateId: String) = sendAction(orgId, OrgAction.CloseDebate(debateId))

    suspend fun post(orgId: String, debateId: String, text: String, files: List<LocalFile>) {
        require(text.isNotBlank() || files.isNotEmpty()) { "Escribe algo o adjunta un archivo" }
        val encrypted = withContext(Dispatchers.Default) { files.map { Chunks.encrypt(it.name, it.mime, it.bytes) } }
        sendAction(orgId, OrgAction.Post(debateId, text.trim(), encrypted.map { it.ref }), encrypted.flatMap { it.chunks })
    }

    /** Devuelve el archivo descifrado, o null si aún faltan trozos por llegar. */
    fun readFile(ref: FileRef): ByteArray? = Chunks.decrypt(ref) { storage.getChunk(it) }

    fun fileProgress(ref: FileRef): Float =
        if (ref.chunks.isEmpty()) 1f else ref.chunks.count { storage.hasChunk(it) }.toFloat() / ref.chunks.size

    fun inviteCode(orgId: String): String {
        val org = orgOrFail(orgId)
        val st = state.value
        val peers = (st.localAddresses + st.knownAddresses).distinct().take(8)
        return InviteCode(orgId, org.name, org.orgBoxPub, peers).encode()
    }

    // ------------------------------------------------------------------ red

    suspend fun addPeer(address: String) {
        val a = PeerAddress.parse(address) ?: error("Dirección no válida. Formato: ip:puerto")
        mutex.withLock { knownAddresses += a.toString(); storage.savePeers(knownAddresses.toList()) }
        refreshPeers()
        scope.launch { dial(a) }
    }

    private suspend fun isConnected(peerId: String) = channelsLock.withLock { peerId in channels }

    /** Conecta y atiende la conexión hasta que se cierra: lanzar siempre en una corrutina aparte. */
    private suspend fun dial(address: PeerAddress) {
        val key = address.toString()
        val connectedHere = channelsLock.withLock {
            if (channels.values.any { it.remote.toString() == key } || key in dialing) true else { dialing += key; false }
        }
        if (connectedHere) return
        try {
            val conn = withTimeout(10_000) { transport.connect(address) }
            channelsLock.withLock { dialing -= key }
            handleConnection(conn, initiator = true)
        } catch (_: Throwable) {
            channelsLock.withLock { dialing -= key }
        }
    }

    private suspend fun handleConnection(conn: Connection, initiator: Boolean) {
        val me = identity ?: run { conn.close(); return }
        val ch = try {
            withTimeout(15_000) { SecureChannel.handshake(conn, me, initiator) }
        } catch (_: Throwable) {
            conn.close(); return
        }
        // Si ya hay canal con ese nodo, se queda el que inició la clave menor (decisión simétrica).
        val keep = channelsLock.withLock {
            val existing = channels[ch.peerId]
            val preferInitiator = me.signPub < ch.peerId
            if (existing == null || initiator == preferInitiator) {
                existing?.close()
                channels[ch.peerId] = ch
                true
            } else false
        }
        if (!keep) { ch.close(); return }
        if (initiator) {
            mutex.withLock { if (knownAddresses.add(ch.remote.toString())) storage.savePeers(knownAddresses.toList()) }
        }
        refreshPeers()
        try {
            ch.send(Wire.Tips(mutex.withLock { tangle.tips() }))
            ch.send(Wire.Peers(mutex.withLock { knownAddresses.toList().take(50) }))
            // Cada mensaje se atiende en su propia corrutina para que el bucle de lectura
            // nunca se bloquee enviando (evita interbloqueos con búferes TCP llenos).
            coroutineScope {
                while (true) {
                    val msg = ch.receive() ?: break
                    launch { runCatching { onMessage(ch, msg) } }
                }
            }
        } catch (_: Throwable) {
        } finally {
            ch.close()
            channelsLock.withLock { if (channels[ch.peerId] === ch) channels.remove(ch.peerId) }
            refreshPeers()
        }
    }

    private suspend fun refreshPeers() {
        val reg = state.value.registry
        val list = channelsLock.withLock { channels.values.map { PeerInfo(it.peerId, reg.handleOf(it.peerId), it.remote.toString()) } }
        val known = mutex.withLock { knownAddresses.toList() }
        _state.update { it.copy(peers = list, knownAddresses = known) }
    }

    private suspend fun broadcast(msg: Wire, except: SecureChannel? = null) {
        val targets = channelsLock.withLock { channels.values.filter { it !== except } }
        for (c in targets) runCatching { c.send(msg) }
    }

    private suspend fun onMessage(from: SecureChannel, msg: Wire) {
        when (msg) {
            is Wire.Tips -> {
                val unknown = mutex.withLock { msg.ids.take(500).filter { it.length == 64 && it !in tangle } }
                if (unknown.isNotEmpty()) from.send(Wire.GetTx(unknown))
            }
            is Wire.GetTx -> {
                val wires = mutex.withLock { msg.ids.take(200).mapNotNull { tangle[it]?.wire() } }
                if (wires.isNotEmpty()) from.send(Wire.TxData(wires))
            }
            is Wire.TxData -> {
                val added = ArrayList<String>()
                val missing = LinkedHashSet<String>()
                withContext(Dispatchers.Default) {
                    for (w in msg.txs.take(200)) {
                        val tx = Tx.parse(w) ?: continue
                        val res = mutex.withLock { tangle.add(tx) }
                        when (res) {
                            is Tangle.AddResult.Added -> mutex.withLock {
                                for (id in res.ids) tangle[id]?.let { storage.appendTx(it.wire()) }
                                added += res.ids
                            }
                            is Tangle.AddResult.MissingParents -> missing += res.missing
                            else -> Unit
                        }
                    }
                }
                if (missing.isNotEmpty()) from.send(Wire.GetTx(missing.toList()))
                if (added.isNotEmpty()) {
                    recompute()
                    broadcast(Wire.Tips(added), except = from)
                    requestMissingChunks()
                }
            }
            is Wire.GetChunk -> {
                for (id in msg.ids.take(16)) {
                    val data = storage.getChunk(id) ?: continue
                    from.send(Wire.ChunkData(id, data.b64()))
                }
            }
            is Wire.ChunkData -> {
                val data = runCatching { msg.data.unb64() }.getOrNull() ?: return
                if (!Chunks.isValidChunk(msg.id, data) || storage.hasChunk(msg.id)) return
                storage.putChunk(msg.id, data)
                mutex.withLock { chunkRequests.remove(msg.id) }
                _state.update { it.copy(chunkVersion = it.chunkVersion + 1) }
            }
            is Wire.Peers -> {
                val newOnes = mutex.withLock {
                    val fresh = msg.addresses.take(50).filter { PeerAddress.parse(it) != null && it !in knownAddresses }
                    if (knownAddresses.size < 500) knownAddresses += fresh
                    if (fresh.isNotEmpty()) storage.savePeers(knownAddresses.toList())
                    fresh
                }
                if (newOnes.isNotEmpty()) refreshPeers()
            }
        }
    }

    /** Pide a los nodos conectados los trozos de archivos de mis organizaciones que aún no tengo. */
    private suspend fun requestMissingChunks() {
        val myOrgs = state.value.orgs.keys
        if (myOrgs.isEmpty()) return
        val now = nowMillis()
        val wanted = mutex.withLock {
            val ids = tangle.all().asSequence()
                .filter { it.kind == TxKind.MSG }
                .mapNotNull { runCatching { PolisJson.decodeFromString(OrgMsg.serializer(), it.body) }.getOrNull() }
                .filter { it.orgId in myOrgs }
                .flatMap { it.chunks.asSequence() }
                .filter { !storage.hasChunk(it) && (chunkRequests[it] ?: 0L) + CHUNK_RETRY_MS < now }
                .distinct().take(64).toList()
            ids.forEach { chunkRequests[it] = now }
            ids
        }
        if (wanted.isNotEmpty()) wanted.chunked(16).forEach { broadcast(Wire.GetChunk(it)) }
    }

    // ------------------------------------------------------------------ publicación

    private fun orgOrFail(orgId: String): OrgView = state.value.orgs[orgId] ?: error("Organización no disponible")

    private suspend fun sendAction(orgId: String, action: OrgAction, chunks: List<Pair<String, ByteArray>> = emptyList()) {
        val me = requireIdentity()
        val keys = mutex.withLock { requireIdentity().orgKeys[orgId] } ?: error("No tienes las claves de esta organización")
        val epoch = keys.currentEpoch
        val key = keys.keys[epoch]?.firstOrNull()?.unb64() ?: error("Clave no disponible")
        val p = pseudonym(orgId)
        val inner = InnerMsg(me.signPub, action, me.sign(InnerMsg.signingBytes(orgId, p.public.b64(), action)))
        val ct = SecretBox.seal(key, PolisJson.encodeToString(InnerMsg.serializer(), inner).utf8(), orgId.utf8())
        val body = OrgMsg(orgId, epoch, ct.b64(), chunks.map { it.first })
        publish(p, TxKind.MSG, PolisJson.encodeToString(OrgMsg.serializer(), body), chunks)
    }

    private suspend fun publishGrant(orgId: String, epoch: Int, recipients: List<String>) {
        val keys = mutex.withLock { requireIdentity().orgKeys[orgId] } ?: error("Sin claves de la organización")
        val material = PolisJson.encodeToString(KeyMaterial.serializer(), KeyMaterial(orgId, keys.orgBoxPriv, keys.orgBoxPub, keys.keys)).utf8()
        val boxes = recipients.distinct().map { SealedBox.seal(it.unb64(), material).b64() }
        publish(pseudonym(orgId), TxKind.GRANT, PolisJson.encodeToString(KeyGrant.serializer(), KeyGrant(orgId, epoch, boxes.shuffled())))
    }

    private suspend fun publish(signer: KeyPair, kind: String, body: String, chunks: List<Pair<String, ByteArray>> = emptyList()): Tx {
        for ((id, data) in chunks) storage.putChunk(id, data)
        val parents = mutex.withLock { tangle.selectParents() }
        val tx = withContext(Dispatchers.Default) { Tx.create(signer, parents, kind, body) }
        mutex.withLock {
            tangle.add(tx, validate = false)
            storage.appendTx(tx.wire())
        }
        recompute()
        broadcast(Wire.Tips(listOf(tx.id())))
        return tx
    }

    // ------------------------------------------------------------------ estado

    private suspend fun recompute() {
        val (ordered, me, count) = mutex.withLock { Triple(tangle.ordered(), identity, tangle.size) }
        val result = withContext(Dispatchers.Default) {
            val reg = StateBuilder.registry(ordered)
            if (me == null) return@withContext Triple(reg, emptyMap<String, OrgView>(), null)
            val keys = StateBuilder.collectKeys(ordered, me)
            val orgs = keys.keys.mapNotNull { id -> StateBuilder.org(ordered, reg, id, keys[id])?.let { id to it } }.toMap()
            Triple(reg, orgs, keys)
        }
        val (reg, orgs, keys) = result
        val updatedIdentity = mutex.withLock {
            val id = identity
            if (id != null && keys != null && keys != id.orgKeys) {
                // Ya admitidos: dejan de figurar como solicitudes pendientes.
                identity = id.copy(orgKeys = keys, requested = id.requested.filterKeys { it !in keys })
                saveIdentity()
            }
            identity
        }
        val pending = updatedIdentity?.requested.orEmpty().filterKeys { orgs[it]?.isMember(updatedIdentity!!.signPub) != true }
        _state.update {
            it.copy(ready = true, identity = updatedIdentity, registry = reg, orgs = orgs, pendingRequests = pending, txCount = count)
        }
    }
}
