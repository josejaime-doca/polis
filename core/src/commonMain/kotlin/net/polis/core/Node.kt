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
import kotlinx.serialization.Serializable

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
    /** Dirección pública abierta en el router (UPnP), si la hay. */
    val publicAddress: String? = null,
    /** IP pública vista por la DHT. */
    val observedIps: List<String> = emptyList(),
    val internetStatus: String = "",
    val txCount: Int = 0,
    val chunkVersion: Int = 0,
) {
    val me: String? get() = identity?.signPub
}

@Serializable
data class BackupFile(val polisBackup: Int = 1, val salt: String, val n: Int, val r: Int, val p: Int, val box: String)

/**
 * Nodo Polis: mantiene el tangle local, aplica las acciones del usuario publicando
 * transacciones firmadas y se sincroniza con los demás nodos sin ningún servidor.
 */
class PolisNode(
    private val storage: Storage,
    private val transport: Transport,
    private val discovery: Discovery?,
    private val scope: CoroutineScope,
    private val rendezvous: Rendezvous? = null,
    private val portMapper: PortMapper? = null,
    private val anonymity: Anonymity? = null,
) {
    companion object {
        private const val MAX_CHANNELS = 24
        private const val GOSSIP_INTERVAL_MS = 15_000L
        private const val CHUNK_RETRY_MS = 30_000L
        private const val INVITE_TTL_MS = 14L * 24 * 3600 * 1000
        private const val DAY_MS = 24L * 3600 * 1000

        fun inviteTopic(token: String): ByteArray = Crypto.sha256("polis-invite|$token".utf8()).copyOf(20)
        fun orgTopic(orgBoxPriv: String, orgId: String, day: Long): ByteArray =
            Crypto.hkdf(orgBoxPriv.unb64(), "polis-rdv|$day".utf8(), orgId.utf8(), 20)
    }

    private val mutex = Mutex()
    private val tangle = Tangle()
    private var identity: Identity? = null

    private val channelsLock = Mutex()
    private val channels = LinkedHashMap<String, SecureChannel>()
    private val knownAddresses = LinkedHashSet<String>()
    private val dialing = HashSet<String>()
    private val chunkRequests = HashMap<String, Long>()
    private val chunkWaiters = HashMap<String, MutableSet<SecureChannel>>()
    private var networkJob: Job? = null
    private val maintaining = Mutex()
    private val maintenanceAttempts = HashMap<String, Long>()

    private val torOn: Boolean get() = anonymity?.enabled == true

    /** Con Tor activo, por internet solo se usan direcciones .onion; en la red local, directas. */
    private fun allowed(address: String): Boolean {
        if (!torOn) return true
        val host = PeerAddress.parse(address)?.host ?: return false
        return Addresses.isOnion(host) || Addresses.isLocal(host)
    }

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
        rendezvous?.stop()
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
            launch { internetLoop() }
            while (true) {
                _state.update { it.copy(localAddresses = selfAddresses()) }
                val tips = mutex.withLock { tangle.tips() }
                broadcast(Wire.Tips(tips))
                requestMissingChunks()
                maintain()
                if (torOn) {
                    // Al activar Tor se cierran las conexiones directas por internet que revelan la IP.
                    val exposed = channelsLock.withLock { channels.values.filter { !allowed(it.remote.toString()) } }
                    exposed.forEach { it.close() }
                }
                val connectedCount = channelsLock.withLock { channels.size }
                if (connectedCount < MAX_CHANNELS) {
                    val candidates = mutex.withLock { knownAddresses.toList() }
                    for (a in candidates.filter { allowed(it) }.shuffled().take(6)) PeerAddress.parse(a)?.let { launch { dial(it) } }
                }
                delay(GOSSIP_INTERVAL_MS)
            }
        }
    }

    /**
     * Conectividad por internet sin servidores propios:
     * 1) abre el puerto en el router si hay UPnP;
     * 2) busca y se anuncia en la DHT pública en puntos de encuentro secretos
     *    (uno por organización, que cambia cada día, y uno por invitación abierta).
     */
    private suspend fun internetLoop() = coroutineScope {
        delay(3_000)
        while (true) {
            if (torOn) {
                // Con Tor no se usa ni la DHT ni UPnP: revelarían la IP pública.
                _state.update { it.copy(publicAddress = null, observedIps = emptyList(), internetStatus = anonymity?.status ?: "") }
                delay(5_000)
                continue
            }
            val mapped = portMapper?.let { pm -> runCatching { pm.map(transport.port) }.getOrNull() }
            _state.update { it.copy(publicAddress = mapped?.toString()) }
            val r = rendezvous
            if (r != null) {
                val topics = rendezvousTopics()
                var found = 0
                for (topic in topics) {
                    if (torOn) break
                    val peers = runCatching { r.lookup(topic) }.getOrDefault(emptyList())
                    val self = selfAddresses().toSet()
                    peers.filter { it.toString() !in self }.take(12).forEach { a ->
                        found++
                        launch { dial(a) }
                    }
                    runCatching { r.announce(topic, transport.port) }
                }
                _state.update {
                    it.copy(
                        observedIps = r.observedAddresses(),
                        internetStatus = when {
                            topics.isEmpty() -> "Sin organizaciones que buscar"
                            r.observedAddresses().isEmpty() -> "Sin acceso a la DHT (¿sin internet?)"
                            else -> "DHT activa · ${topics.size} puntos de encuentro · $found nodos encontrados"
                        },
                    )
                }
            }
            val connected = channelsLock.withLock { channels.size }
            // Espera en tramos cortos para reaccionar enseguida si se activa Tor.
            val wait = if (connected == 0) 90_000L else 10 * 60_000L
            var waited = 0L
            while (waited < wait && !torOn) { delay(5_000); waited += 5_000 }
        }
    }

    private suspend fun rendezvousTopics(): List<ByteArray> {
        val me = mutex.withLock { identity } ?: return emptyList()
        val now = nowMillis()
        val day = now / DAY_MS
        val topics = ArrayList<ByteArray>()
        for ((orgId, k) in me.orgKeys) {
            if (k.orgBoxPriv.isBlank()) continue
            if (state.value.orgs[orgId]?.isMember(me.signPub) != true) continue
            topics += orgTopic(k.orgBoxPriv, orgId, day)
        }
        me.invites.values.filter { it.second > now }.forEach { topics += inviteTopic(it.first) }
        me.requestedTokens.values.forEach { topics += inviteTopic(it) }
        return topics
    }

    private fun selfAddresses(): List<String> {
        val local = transport.localAddresses().map { it.toString() }
        if (torOn) {
            val onion = anonymity?.onionAddress?.let { PeerAddress(it, Addresses.ONION_PORT).toString() }
            return (listOfNotNull(onion) + local.filter { allowed(it) }).distinct()
        }
        return (listOfNotNull(state.value.publicAddress) + local).distinct()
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

    /** Copia de seguridad de la identidad (claves incluidas) cifrada con contraseña (scrypt + ChaCha20-Poly1305). */
    suspend fun exportBackup(password: String): String {
        require(password.length >= 8) { "La contraseña debe tener al menos 8 caracteres" }
        val json = mutex.withLock { PolisJson.encodeToString(Identity.serializer(), requireIdentity()) }
        return withContext(Dispatchers.Default) {
            val salt = Crypto.randomBytes(16)
            val key = Crypto.scrypt(password.utf8(), salt, 32768, 8, 1, 32)
            val box = SecretBox.seal(key, json.utf8(), "polis-backup".utf8())
            PolisJson.encodeToString(BackupFile.serializer(), BackupFile(1, salt.b64(), 32768, 8, 1, box.b64()))
        }
    }

    suspend fun restoreBackup(backup: String, password: String) {
        if (identity != null) error("Ya hay una identidad en este dispositivo")
        val file = runCatching { PolisJson.decodeFromString(BackupFile.serializer(), backup.trim()) }.getOrNull()
            ?: error("El archivo no es una copia de seguridad de Polis")
        val json = withContext(Dispatchers.Default) {
            val key = Crypto.scrypt(password.utf8(), file.salt.unb64(), file.n, file.r, file.p, 32)
            SecretBox.open(key, file.box.unb64(), "polis-backup".utf8())
        } ?: error("Contraseña incorrecta")
        val restored = PolisJson.decodeFromString(Identity.serializer(), json.decodeToString())
        mutex.withLock { identity = restored; saveIdentity() }
        recompute()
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

    private suspend fun voteKey(orgId: String): KeyPair = mutex.withLock {
        val id = requireIdentity()
        id.voteKeys[orgId]?.let { return@withLock KeyPair(it.first.unb64(), it.second.unb64()) }
        val kp = Ring.keyPair()
        identity = id.copy(voteKeys = id.voteKeys + (orgId to (kp.private.b64() to kp.public.b64())))
        saveIdentity()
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
        maintain()
    }

    /** Une a una organización a partir de un código de invitación: añade sus nodos y pide el ingreso. */
    suspend fun acceptInvite(code: String, note: String) {
        val invite = InviteCode.decode(code) ?: error("Código de invitación no válido")
        mutex.withLock {
            invite.peers.forEach { knownAddresses += it }
            storage.savePeers(knownAddresses.toList())
        }
        invite.peers.mapNotNull { PeerAddress.parse(it) }.forEach { a -> scope.launch { dial(a) } }
        requestJoin(invite.orgId, invite.name, invite.orgBoxPub, note, invite.token)
    }

    suspend fun requestJoin(orgId: String, name: String, orgBoxPub: String, note: String, token: String = "") {
        val me = requireIdentity()
        if (state.value.orgs[orgId]?.isMember(me.signPub) == true) error("Ya eres miembro de #$name")
        val p = pseudonym(orgId)
        val inner = JoinInner(me.signPub, me.boxPub, me.handle, p.public.b64(), note.take(500))
        val signed = inner.copy(sig = me.sign(inner.signingBytes(orgId)))
        val sealed = SealedBox.seal(orgBoxPub.unb64(), PolisJson.encodeToString(JoinInner.serializer(), signed).utf8())
        mutex.withLock {
            identity = requireIdentity().let {
                it.copy(
                    requested = it.requested + (orgId to name),
                    requestedTokens = if (token.isBlank()) it.requestedTokens else it.requestedTokens + (orgId to token),
                )
            }
            saveIdentity()
        }
        publish(p, TxKind.JOIN, PolisJson.encodeToString(JoinRequest.serializer(), JoinRequest(orgId, sealed.b64())))
        if (token.isNotBlank() && !torOn) rendezvous?.let { r -> scope.launch { lookupNow(r, inviteTopic(token)) } }
    }

    private suspend fun lookupNow(r: Rendezvous, topic: ByteArray) {
        val peers = runCatching { r.lookup(topic) }.getOrDefault(emptyList())
        peers.take(12).forEach { a -> scope.launch { dial(a) } }
        runCatching { r.announce(topic, transport.port) }
    }

    suspend fun approveJoin(orgId: String, join: JoinView, roleId: String) {
        val org = orgOrFail(orgId)
        sendAction(orgId, OrgAction.AddMember(join.identity, join.boxPub, roleId))
        publishGrant(orgId, org.currentEpoch, listOf(join.boxPub))
        maintain()
    }

    suspend fun setRole(orgId: String, member: String, roleId: String) {
        sendAction(orgId, OrgAction.SetRole(member, roleId))
        maintain()
    }

    suspend fun setAdmin(orgId: String, member: String, admin: Boolean) {
        sendAction(orgId, OrgAction.SetAdmin(member, admin))
        maintain()
    }

    suspend fun defineRole(orgId: String, role: Role) = sendAction(orgId, OrgAction.DefineRole(role))

    suspend fun setAppearance(orgId: String, color: String, logo: LocalFile?, keepLogo: Boolean) {
        val org = orgOrFail(orgId)
        val enc = logo?.let {
            require(it.mime.startsWith("image/")) { "El logo debe ser una imagen" }
            require(it.bytes.size <= 2 * 1024 * 1024) { "El logo no puede superar 2 MB" }
            withContext(Dispatchers.Default) { Chunks.encrypt(it.name, it.mime, it.bytes) }
        }
        val ref = enc?.ref ?: if (keepLogo) org.logo else null
        val chunks = enc?.chunks ?: ref?.chunks?.mapNotNull { id -> storage.getChunk(id)?.let { id to it } } ?: emptyList()
        sendAction(orgId, OrgAction.SetAppearance(color, ref), chunks)
    }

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
            identity = id.withOrgKeys(orgId, k.copy(keys = mapOf(newEpoch to listOf(Crypto.randomBytes(32).b64())), financeKeys = emptyMap()))
            saveIdentity()
        }
        publishGrant(orgId, newEpoch, org.members.values.map { it.boxPub }.filter { it.isNotBlank() })
        maintain()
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

    // ------------------------------------------------------------------ votaciones

    suspend fun createPoll(
        orgId: String, title: String, description: String, options: List<String>,
        maxChoices: Int, secret: Boolean, closesAt: Long, minRank: Int,
    ) {
        val org = orgOrFail(orgId)
        val opts = options.map { it.trim() }.filter { it.isNotEmpty() }
        require(title.isNotBlank()) { "La votación necesita un título" }
        require(opts.size in 2..20) { "Pon entre 2 y 20 opciones" }
        require(closesAt > nowMillis()) { "La fecha de cierre debe ser futura" }
        val eligible = if (secret) {
            org.members.keys.filter { org.can(it, Perm.VOTE) && org.rankOf(it) >= minRank }.mapNotNull { org.voteKeys[it] }.distinct()
        } else emptyList()
        if (secret) require(eligible.isNotEmpty()) { "Ningún miembro con derecho a voto tiene aún su clave de voto registrada" }
        sendAction(orgId, OrgAction.CreatePoll(Crypto.randomBytes(12).hex(), title.trim(), description.trim(), opts,
            maxChoices.coerceIn(1, opts.size), secret, closesAt, minRank, eligible))
    }

    suspend fun vote(orgId: String, pollId: String, choices: List<Int>) {
        val org = orgOrFail(orgId)
        val poll = org.polls.firstOrNull { it.id == pollId } ?: error("Votación no encontrada")
        require(poll.isOpen(nowMillis())) { "La votación está cerrada" }
        require(choices.isNotEmpty() && choices.size <= poll.maxChoices) { "Elige entre 1 y ${poll.maxChoices} opciones" }
        if (!poll.secret) {
            sendAction(orgId, OrgAction.Vote(pollId, choices.sorted()))
            return
        }
        val vk = voteKey(orgId)
        val myKey = vk.public.b64()
        val index = poll.eligible.indexOf(myKey)
        require(index >= 0) { "No figurabas en el censo cuando se convocó esta votación" }
        val ring = poll.eligible.map { it.unb64() }
        val ctx = SecretBallot.context(orgId, pollId)
        require(Ring.keyImage(vk.private, ring, ctx) !in poll.keyImages) { "Ya has votado en esta votación" }
        val sorted = choices.sorted()
        val sig = withContext(Dispatchers.Default) { Ring.sign(SecretBallot.message(orgId, pollId, sorted), ring, index, vk.private, ctx) }
        val ballot = PolisJson.encodeToString(SecretBallot.serializer(), SecretBallot(pollId, sorted, sig))
        val keys = mutex.withLock { requireIdentity().orgKeys[orgId] } ?: error("No tienes las claves de esta organización")
        val epoch = keys.currentEpoch
        val key = keys.keys[epoch]?.firstOrNull()?.unb64() ?: error("Clave no disponible")
        val ct = SecretBox.seal(key, ballot.utf8(), orgId.utf8())
        // Autor de un solo uso: la papeleta no se puede vincular con nadie.
        publish(Crypto.ed25519KeyPair(), TxKind.BALLOT, PolisJson.encodeToString(OrgMsg.serializer(), OrgMsg(orgId, epoch, ct.b64())))
    }

    /** ¿He votado ya? En voto secreto se comprueba con mi imagen de clave, que solo yo puedo calcular. */
    fun hasVoted(orgId: String, poll: PollView): Boolean {
        val me = identity ?: return false
        if (!poll.secret) return me.signPub in poll.votes
        val vk = me.voteKeys[orgId] ?: return false
        if (vk.second !in poll.eligible) return false
        val img = Ring.keyImage(vk.first.unb64(), poll.eligible.map { it.unb64() }, SecretBallot.context(orgId, poll.id))
        return img in poll.keyImages
    }

    fun canVoteIn(orgId: String, poll: PollView): Boolean {
        val me = identity ?: return false
        val org = state.value.orgs[orgId] ?: return false
        if (!org.can(me.signPub, Perm.VOTE) || org.rankOf(me.signPub) < poll.minRank) return false
        return !poll.secret || me.voteKeys[orgId]?.second in poll.eligible
    }

    suspend fun closePoll(orgId: String, pollId: String) = sendAction(orgId, OrgAction.ClosePoll(pollId))

    // ------------------------------------------------------------------ contabilidad

    suspend fun addLedgerEntry(orgId: String, data: LedgerData, files: List<LocalFile>) {
        val org = orgOrFail(orgId)
        require(org.can(requireIdentity().signPub, Perm.EDIT_ACCOUNTS)) { "Tu cargo no permite editar la contabilidad" }
        require(data.amountCents > 0) { "El importe debe ser mayor que cero" }
        val epoch = org.financeEpoch ?: error("La clave de finanzas aún no se ha creado; espera unos segundos")
        val finKey = mutex.withLock { requireIdentity().orgKeys[orgId]?.financeKeys?.get(epoch)?.firstOrNull() }
            ?: error("Aún no has recibido la clave de finanzas")
        val encrypted = withContext(Dispatchers.Default) { files.map { Chunks.encrypt(it.name, it.mime, it.bytes) } }
        val full = data.copy(files = encrypted.map { it.ref })
        val ct = SecretBox.seal(finKey.unb64(), PolisJson.encodeToString(LedgerData.serializer(), full).utf8(), "fin|$orgId".utf8())
        sendAction(orgId, OrgAction.Ledger(Crypto.randomBytes(12).hex(), epoch, ct.b64()), encrypted.flatMap { it.chunks })
    }

    suspend fun voidLedgerEntry(orgId: String, entryId: String, reason: String) =
        sendAction(orgId, OrgAction.VoidEntry(entryId, reason.trim()))

    // ------------------------------------------------------------------ invitaciones

    /** Código de invitación con un punto de encuentro secreto en la DHT (válido 14 días). */
    suspend fun inviteCode(orgId: String): String {
        val org = orgOrFail(orgId)
        val now = nowMillis()
        val token = mutex.withLock {
            val id = requireIdentity()
            val existing = id.invites[orgId]?.takeIf { it.second > now + DAY_MS }
            existing?.first ?: Crypto.randomBytes(16).b64().also { t ->
                identity = id.copy(invites = id.invites.filterValues { it.second > now } + (orgId to (t to now + INVITE_TTL_MS)))
                saveIdentity()
            }
        }
        if (!torOn) rendezvous?.let { r -> scope.launch { lookupNow(r, inviteTopic(token)) } }
        val st = state.value
        val peers = (selfAddresses() + st.knownAddresses).filter { allowed(it) }.distinct().take(10)
        return InviteCode(orgId, org.name, org.orgBoxPub, peers, token).encode()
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
        if (!allowed(key)) return
        if (key in selfAddresses()) return
        val onion = Addresses.isOnion(address.host)
        val skip = channelsLock.withLock {
            if (channels.values.any { it.remote.toString() == key } || key in dialing) true else { dialing += key; false }
        }
        if (skip) return
        try {
            // Por Tor, establecer el circuito hasta un servicio .onion puede tardar hasta un minuto.
            val conn = withTimeout(if (onion) 120_000 else 10_000) { transport.connect(address) }
            channelsLock.withLock { dialing -= key }
            handleConnection(conn, initiator = true)
        } catch (_: Throwable) {
            channelsLock.withLock { dialing -= key }
        }
    }

    private suspend fun handleConnection(conn: Connection, initiator: Boolean) {
        val me = identity ?: run { conn.close(); return }
        val ch = try {
            withTimeout(60_000) { SecureChannel.handshake(conn, me, initiator) }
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
            ch.send(Wire.Peers((selfAddresses() + mutex.withLock { knownAddresses.toList() }).filter { allowed(it) }.distinct().take(50)))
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
            mutex.withLock { chunkWaiters.values.forEach { it.remove(ch) } }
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
                    scope.launch { maintain() }
                }
            }
            is Wire.GetChunk -> {
                // Lo que no tengamos lo pedimos a los demás y lo reenviamos al llegar:
                // así los trozos cruzan nodos intermedios aunque no sean miembros (no pueden leerlos).
                val forward = ArrayList<String>()
                for (id in msg.ids.take(16)) {
                    val data = storage.getChunk(id)
                    if (data != null) {
                        from.send(Wire.ChunkData(id, data.b64()))
                    } else {
                        val now = nowMillis()
                        mutex.withLock {
                            chunkWaiters.getOrPut(id) { HashSet() } += from
                            if ((chunkRequests[id] ?: 0L) + CHUNK_RETRY_MS < now) { chunkRequests[id] = now; forward += id }
                        }
                    }
                }
                if (forward.isNotEmpty()) broadcast(Wire.GetChunk(forward), except = from)
            }
            is Wire.ChunkData -> {
                val data = runCatching { msg.data.unb64() }.getOrNull() ?: return
                if (!Chunks.isValidChunk(msg.id, data)) return
                val fresh = !storage.hasChunk(msg.id)
                if (fresh) storage.putChunk(msg.id, data)
                val waiters = mutex.withLock { chunkRequests.remove(msg.id); chunkWaiters.remove(msg.id) }.orEmpty()
                for (w in waiters) if (w !== from) runCatching { w.send(msg) }
                if (fresh) _state.update { it.copy(chunkVersion = it.chunkVersion + 1) }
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

    // ------------------------------------------------------------------ mantenimiento automático

    private fun attempt(key: String): Boolean {
        val now = nowMillis()
        val last = maintenanceAttempts[key]
        if (last != null && now - last < 10 * 60_000) return false
        maintenanceAttempts[key] = now
        return true
    }

    /**
     * Tareas que el propio nodo hace solo:
     * - registrar mi clave de voto en cada organización;
     * - (administración/tesorería) crear la clave de finanzas, entregarla a quien
     *   tenga permiso de ver la contabilidad y rotarla cuando alguien lo pierde.
     */
    private suspend fun maintain() {
        if (!maintaining.tryLock()) return
        try {
            val me = identity ?: return
            for (org in state.value.orgs.values) {
                val my = me.signPub
                if (!org.isMember(my)) continue
                runCatching {
                    if (org.voteKeys[my] == null && attempt("vk:${org.orgId}")) {
                        val vk = voteKey(org.orgId)
                        sendAction(org.orgId, OrgAction.VoteKey(vk.public.b64()))
                    }
                    if (org.isAdmin(my) || org.can(my, Perm.EDIT_ACCOUNTS)) maintainFinance(org)
                }
            }
        } finally {
            maintaining.unlock()
        }
    }

    private suspend fun maintainFinance(org: OrgView) {
        val me = requireIdentity()
        val readers = org.financeReaders()
        val epoch = org.financeEpoch
        if (epoch == null) {
            if (org.isAdmin(me.signPub) && attempt("fin0:${org.orgId}")) createFinanceEpoch(org, 0, readers)
            return
        }
        val myKeys = me.orgKeys[org.orgId]?.financeKeys?.get(epoch) ?: return
        if (myKeys.isEmpty()) return
        val granted = org.financeAccess[epoch].orEmpty()
        val revoked = granted - readers
        if (revoked.isNotEmpty()) {
            if (org.isAdmin(me.signPub) && attempt("finrot:${org.orgId}:$epoch")) createFinanceEpoch(org, epoch + 1, readers)
            return
        }
        val missing = readers - granted
        if (missing.isNotEmpty() && attempt("fingrant:${org.orgId}:$epoch:${missing.sorted().joinToString()}")) {
            publishGrant(org.orgId, epoch, missing.mapNotNull { org.members[it]?.boxPub?.takeIf { b -> b.isNotBlank() } }, GrantScope.FINANCE)
            sendAction(org.orgId, OrgAction.FinanceAccess(epoch, missing.toList()))
        }
    }

    private suspend fun createFinanceEpoch(org: OrgView, epoch: Int, readers: Set<String>) {
        mutex.withLock {
            val id = requireIdentity()
            val k = id.orgKeys[org.orgId] ?: return
            identity = id.withOrgKeys(org.orgId, k.copy(financeKeys = OrgKeys.mergeMaps(k.financeKeys, mapOf(epoch to listOf(Crypto.randomBytes(32).b64())))))
            saveIdentity()
        }
        publishGrant(org.orgId, epoch, readers.mapNotNull { org.members[it]?.boxPub?.takeIf { b -> b.isNotBlank() } }, GrantScope.FINANCE)
        sendAction(org.orgId, OrgAction.FinanceAccess(epoch, readers.toList()))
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

    private suspend fun publishGrant(orgId: String, epoch: Int, recipients: List<String>, scope: String = GrantScope.ORG) {
        if (recipients.isEmpty()) return
        val keys = mutex.withLock { requireIdentity().orgKeys[orgId] } ?: error("Sin claves de la organización")
        val km = if (scope == GrantScope.FINANCE) KeyMaterial(orgId, "", "", keys.financeKeys, scope)
        else KeyMaterial(orgId, keys.orgBoxPriv, keys.orgBoxPub, keys.keys, scope)
        val material = PolisJson.encodeToString(KeyMaterial.serializer(), km).utf8()
        val boxes = recipients.distinct().map { SealedBox.seal(it.unb64(), material).b64() }
        publish(pseudonym(orgId), TxKind.GRANT, PolisJson.encodeToString(KeyGrant.serializer(), KeyGrant(orgId, epoch, boxes.shuffled(), scope)))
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
                val admitted = keys.keys.filter { orgs[it]?.isMember(id.signPub) == true }.toSet()
                identity = id.copy(
                    orgKeys = keys,
                    requested = id.requested.filterKeys { it !in admitted },
                    requestedTokens = id.requestedTokens.filterKeys { it !in admitted },
                )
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
