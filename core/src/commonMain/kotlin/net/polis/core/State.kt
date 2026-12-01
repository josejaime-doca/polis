package net.polis.core

// ---------- Vistas calculadas a partir del tangle ----------

data class UserView(val signPub: String, val handle: String, val boxPub: String)

data class OrgSummary(val orgId: String, val name: String, val orgBoxPub: String, val txId: String)

data class MemberView(
    val identity: String,
    val handle: String,
    val boxPub: String,
    val roleId: String,
    val admin: Boolean,
)

data class PostView(
    val id: String,
    val author: String,
    val authorHandle: String,
    val time: Long,
    val text: String,
    val files: List<FileRef>,
)

data class DebateView(
    val id: String,
    val title: String,
    val description: String,
    val author: String,
    val authorHandle: String,
    val time: Long,
    val closed: Boolean,
    val posts: List<PostView>,
)

data class JoinView(val identity: String, val handle: String, val boxPub: String, val note: String, val time: Long)

data class PollView(
    val id: String,
    val title: String,
    val description: String,
    val options: List<String>,
    val maxChoices: Int,
    val secret: Boolean,
    val closesAt: Long,
    val minRank: Int,
    val creator: String,
    val creatorHandle: String,
    val time: Long,
    val closedManually: Boolean,
    /** Voto secreto: claves de voto con derecho. */
    val eligible: List<String>,
    /** Voto nominal: identidad -> opciones elegidas. */
    val votes: Map<String, List<Int>>,
    /** Voto secreto: imágenes de clave ya usadas (una por votante, anónimas). */
    val keyImages: Set<String>,
    val tallies: List<Int>,
) {
    fun isOpen(now: Long) = !closedManually && now <= closesAt
    val turnout: Int get() = if (secret) keyImages.size else votes.size
}

data class LedgerEntryView(
    val id: String,
    val author: String,
    val authorHandle: String,
    val time: Long,
    val epoch: Int,
    /** null si no tenemos la clave de finanzas. */
    val data: LedgerData?,
    val voided: Boolean,
    val voidReason: String,
)

data class OrgView(
    val orgId: String,
    val name: String,
    val orgBoxPub: String,
    val description: String,
    val founder: String?,
    val roles: Map<String, Role>,
    val members: Map<String, MemberView>,
    val debates: List<DebateView>,
    val pendingJoins: List<JoinView>,
    val currentEpoch: Int,
    val color: String = DEFAULT_COLOR,
    val logo: FileRef? = null,
    val polls: List<PollView> = emptyList(),
    val ledger: List<LedgerEntryView> = emptyList(),
    /** identidad -> clave pública de voto. */
    val voteKeys: Map<String, String> = emptyMap(),
    /** epoch de finanzas -> miembros que han recibido esa clave. */
    val financeAccess: Map<Int, Set<String>> = emptyMap(),
) {
    companion object {
        const val DEFAULT_COLOR = "#37474F"
    }

    fun roleOf(identity: String): Role? = members[identity]?.let { roles[it.roleId] }
    fun isMember(identity: String) = identity in members
    fun isAdmin(identity: String) = members[identity]?.admin == true
    fun can(identity: String, perm: Perm): Boolean {
        val m = members[identity] ?: return false
        return m.admin || roles[m.roleId]?.perms?.contains(perm) == true
    }
    fun rankOf(identity: String): Int = if (isAdmin(identity)) Int.MAX_VALUE else roleOf(identity)?.rank ?: 0
    val financeEpoch: Int? get() = financeAccess.keys.maxOrNull()
    fun financeReaders(): Set<String> = members.keys.filter { can(it, Perm.VIEW_ACCOUNTS) }.toSet()
}

data class Registry(
    val users: Map<String, UserView>,
    val handles: Map<String, String>,
    val orgs: Map<String, OrgSummary>,
    val orgNames: Map<String, String>,
) {
    fun handleOf(signPub: String): String = users[signPub]?.handle ?: "anon-${shortId(signPub)}"
}

/**
 * Recorre el tangle en orden determinista y calcula el registro global de nombres
 * y el estado de las organizaciones que este dispositivo puede descifrar.
 * Todas las reglas de permisos se aplican aquí: una acción sin permiso se ignora.
 */
object StateBuilder {
    private val COLOR = Regex("^#[0-9A-Fa-f]{6}$")

    fun registry(ordered: List<Pair<String, Tx>>): Registry {
        val users = LinkedHashMap<String, UserView>()
        val handles = HashMap<String, String>()
        val orgs = LinkedHashMap<String, OrgSummary>()
        val orgNames = HashMap<String, String>()
        for ((id, tx) in ordered) {
            when (tx.kind) {
                TxKind.USER -> {
                    val body = decode(RegisterUser.serializer(), tx.body) ?: continue
                    val h = Names.normalizeHandle(body.handle)
                    // Primer registro gana; una identidad solo tiene un @usuario.
                    if (!Names.isValidHandle(h) || h in handles || tx.author in users) continue
                    users[tx.author] = UserView(tx.author, h, body.boxPub)
                    handles[h] = tx.author
                }
                TxKind.ORG -> {
                    val body = decode(CreateOrg.serializer(), tx.body) ?: continue
                    val n = Names.normalizeOrg(body.name)
                    if (!Names.isValidOrg(n) || n in orgNames || body.orgId in orgs) continue
                    if (body.orgId.length != 32) continue
                    orgs[body.orgId] = OrgSummary(body.orgId, n, body.orgBoxPub, id)
                    orgNames[n] = body.orgId
                }
            }
        }
        return Registry(users, handles, orgs, orgNames)
    }

    /** Extrae de los repartos de claves todo lo que este usuario puede abrir. */
    fun collectKeys(ordered: List<Pair<String, Tx>>, me: Identity): Map<String, OrgKeys> {
        val result = HashMap<String, OrgKeys>(me.orgKeys)
        val box = me.boxKeyPair
        for ((_, tx) in ordered) {
            if (tx.kind != TxKind.GRANT) continue
            val g = decode(KeyGrant.serializer(), tx.body) ?: continue
            for (b in g.boxes) {
                val raw = runCatching { SealedBox.open(box, b.unb64()) }.getOrNull() ?: continue
                val km = decode(KeyMaterial.serializer(), raw.decodeToString()) ?: continue
                if (km.orgId != g.orgId || km.scope != g.scope) continue
                val k = if (km.scope == GrantScope.FINANCE) OrgKeys("", "", emptyMap(), km.keys)
                else OrgKeys(km.orgBoxPriv, km.orgBoxPub, km.keys)
                result[g.orgId] = result[g.orgId]?.merge(k) ?: k
            }
        }
        return result
    }

    private fun validChoices(choices: List<Int>, poll: PollView) =
        choices.isNotEmpty() && choices.size <= poll.maxChoices && choices.toSet().size == choices.size &&
            choices.all { it in poll.options.indices }

    fun org(ordered: List<Pair<String, Tx>>, registry: Registry, orgId: String, keys: OrgKeys?): OrgView? {
        val summary = registry.orgs[orgId] ?: return null
        val founderTx = ordered.firstOrNull { it.first == summary.txId }?.second ?: return null
        val founderPseudonym = founderTx.author

        var description = ""
        var founder: String? = null
        var color = OrgView.DEFAULT_COLOR
        var logo: FileRef? = null
        val roles = LinkedHashMap<String, Role>()
        val members = LinkedHashMap<String, MemberView>()
        val bindings = HashMap<String, String>() // seudónimo -> identidad
        val debates = LinkedHashMap<String, DebateView>()
        val joins = LinkedHashMap<String, JoinView>()
        val polls = LinkedHashMap<String, PollView>()
        val ledger = LinkedHashMap<String, LedgerEntryView>()
        val voteKeys = LinkedHashMap<String, String>()
        val financeAccess = HashMap<Int, MutableSet<String>>()
        val epochKeys = keys?.keys.orEmpty().mapValues { (_, l) -> l.map { it.unb64() } }
        val financeKeys = keys?.financeKeys.orEmpty().mapValues { (_, l) -> l.map { it.unb64() } }

        fun view() = OrgView(
            orgId, summary.name, summary.orgBoxPub, description, founder, roles, members,
            debates.values.toList(), joins.values.toList(), keys?.currentEpoch ?: 0,
            color, logo, polls.values.toList(), ledger.values.toList(), voteKeys,
            financeAccess.mapValues { it.value.toSet() },
        )

        fun openOrgMsg(tx: Tx): Pair<OrgMsg, ByteArray>? {
            val msg = decode(OrgMsg.serializer(), tx.body) ?: return null
            if (msg.orgId != orgId) return null
            val ct = runCatching { msg.ct.unb64() }.getOrNull() ?: return null
            val plain = epochKeys[msg.epoch].orEmpty().firstNotNullOfOrNull { SecretBox.open(it, ct, orgId.utf8()) } ?: return null
            return msg to plain
        }

        for ((id, tx) in ordered) {
            when (tx.kind) {
                TxKind.JOIN -> {
                    if (keys == null || keys.orgBoxPriv.isBlank()) continue
                    val jr = decode(JoinRequest.serializer(), tx.body) ?: continue
                    if (jr.orgId != orgId) continue
                    val orgBox = KeyPair(keys.orgBoxPriv.unb64(), keys.orgBoxPub.unb64())
                    val raw = runCatching { SealedBox.open(orgBox, jr.sealed.unb64()) }.getOrNull() ?: continue
                    val inner = decode(JoinInner.serializer(), raw.decodeToString()) ?: continue
                    if (inner.pseudonym != tx.author) continue
                    val ok = runCatching {
                        Crypto.ed25519Verify(inner.identity.unb64(), inner.signingBytes(orgId), inner.sig.unb64())
                    }.getOrDefault(false)
                    if (!ok || inner.identity in members) continue
                    joins[inner.identity] = JoinView(inner.identity, registry.handleOf(inner.identity), inner.boxPub, inner.note, tx.time)
                }

                TxKind.BALLOT -> {
                    val (_, plain) = openOrgMsg(tx) ?: continue
                    val ballot = decode(SecretBallot.serializer(), plain.decodeToString()) ?: continue
                    val poll = polls[ballot.pollId] ?: continue
                    if (!poll.secret || poll.closedManually || tx.time > poll.closesAt) continue
                    if (!validChoices(ballot.choices, poll) || ballot.ring.keyImage in poll.keyImages) continue
                    val ring = poll.eligible.map { it.unb64() }
                    val ok = Ring.verify(SecretBallot.message(orgId, poll.id, ballot.choices), ring, ballot.ring, SecretBallot.context(orgId, poll.id))
                    if (!ok) continue
                    val tallies = poll.tallies.toMutableList()
                    ballot.choices.forEach { tallies[it]++ }
                    polls[poll.id] = poll.copy(keyImages = poll.keyImages + ballot.ring.keyImage, tallies = tallies)
                }

                TxKind.MSG -> {
                    val (msg, plain) = openOrgMsg(tx) ?: continue
                    val inner = decode(InnerMsg.serializer(), plain.decodeToString()) ?: continue
                    val sigOk = runCatching {
                        Crypto.ed25519Verify(inner.identity.unb64(), InnerMsg.signingBytes(orgId, tx.author, inner.action), inner.sig.unb64())
                    }.getOrDefault(false)
                    if (!sigOk) continue
                    // Un seudónimo pertenece siempre a la misma identidad.
                    val bound = bindings[tx.author]
                    if (bound != null && bound != inner.identity) continue
                    val actor = inner.identity
                    val action = inner.action

                    if (action is OrgAction.Found) {
                        if (founder != null || tx.author != founderPseudonym) continue
                        if (action.roles.none { it.id == action.founderRole }) continue
                        founder = actor
                        description = action.description
                        action.roles.forEach { roles[it.id] = it }
                        val boxPub = registry.users[actor]?.boxPub ?: ""
                        members[actor] = MemberView(actor, registry.handleOf(actor), boxPub, action.founderRole, admin = true)
                        bindings[tx.author] = actor
                        continue
                    }
                    if (actor !in members) continue
                    bindings[tx.author] = actor
                    val cur = view()

                    when (action) {
                        is OrgAction.Found -> Unit
                        is OrgAction.AddMember -> {
                            val role = roles[action.roleId] ?: continue
                            if (!cur.can(actor, Perm.MANAGE_MEMBERS)) continue
                            if (!cur.isAdmin(actor) && role.rank >= cur.rankOf(actor)) continue
                            if (action.member in members) continue
                            members[action.member] = MemberView(action.member, registry.handleOf(action.member), action.boxPub, role.id, false)
                            joins.remove(action.member)
                        }
                        is OrgAction.SetRole -> {
                            val target = members[action.member] ?: continue
                            val role = roles[action.roleId] ?: continue
                            if (!cur.can(actor, Perm.MANAGE_MEMBERS)) continue
                            if (!cur.isAdmin(actor) && (role.rank >= cur.rankOf(actor) || cur.rankOf(target.identity) >= cur.rankOf(actor))) continue
                            members[action.member] = target.copy(roleId = role.id)
                        }
                        is OrgAction.SetAdmin -> {
                            val target = members[action.member] ?: continue
                            if (!cur.isAdmin(actor) || target.identity == founder) continue
                            members[action.member] = target.copy(admin = action.admin)
                        }
                        is OrgAction.RemoveMember -> {
                            val target = members[action.member] ?: continue
                            if (target.identity == founder) continue
                            val allowed = actor == target.identity ||
                                cur.isAdmin(actor) ||
                                (cur.can(actor, Perm.MANAGE_MEMBERS) && cur.rankOf(target.identity) < cur.rankOf(actor))
                            if (!allowed) continue
                            members.remove(action.member)
                            voteKeys.remove(action.member)
                        }
                        is OrgAction.DefineRole -> {
                            if (!cur.can(actor, Perm.MANAGE_ROLES)) continue
                            if (!cur.isAdmin(actor) && action.role.rank >= cur.rankOf(actor)) continue
                            roles[action.role.id] = action.role
                        }
                        is OrgAction.CreateDebate -> {
                            if (!cur.can(actor, Perm.CREATE_DEBATE) || action.debateId in debates) continue
                            debates[action.debateId] = DebateView(action.debateId, action.title.take(200), action.description.take(4000),
                                actor, registry.handleOf(actor), tx.time, false, emptyList())
                        }
                        is OrgAction.CloseDebate -> {
                            val d = debates[action.debateId] ?: continue
                            if (d.author != actor && !cur.can(actor, Perm.MODERATE)) continue
                            debates[action.debateId] = d.copy(closed = true)
                        }
                        is OrgAction.Post -> {
                            val d = debates[action.debateId] ?: continue
                            if (d.closed || !cur.can(actor, Perm.POST)) continue
                            val files = action.files.filter { f -> f.chunks.all { it in msg.chunks } }
                            debates[action.debateId] = d.copy(posts = d.posts + PostView(id, actor, registry.handleOf(actor), tx.time, action.text.take(10_000), files))
                        }
                        is OrgAction.SetAppearance -> {
                            if (!cur.isAdmin(actor) || !COLOR.matches(action.color)) continue
                            color = action.color.uppercase()
                            logo = action.logo?.takeIf { l ->
                                l.mime.startsWith("image/") && l.size <= 2L * 1024 * 1024 && l.chunks.all { it in msg.chunks }
                            }
                        }
                        is OrgAction.VoteKey -> {
                            val k = runCatching { action.key.unb64() }.getOrNull() ?: continue
                            if (k.size != 33) continue
                            voteKeys[actor] = action.key
                        }
                        is OrgAction.CreatePoll -> {
                            if (!cur.can(actor, Perm.CREATE_VOTE) || action.pollId in polls) continue
                            if (action.options.size !in 2..20 || action.maxChoices !in 1..action.options.size) continue
                            if (action.closesAt <= tx.time || action.title.isBlank()) continue
                            if (action.secret) {
                                if (action.eligible.isEmpty() || action.eligible.toSet().size != action.eligible.size) continue
                                val allowedKeys = members.keys
                                    .filter { cur.can(it, Perm.VOTE) && cur.rankOf(it) >= action.minRank }
                                    .mapNotNull { voteKeys[it] }.toSet()
                                if (!allowedKeys.containsAll(action.eligible)) continue
                            }
                            polls[action.pollId] = PollView(
                                action.pollId, action.title.take(200), action.description.take(4000),
                                action.options.map { it.take(200) }, action.maxChoices, action.secret, action.closesAt,
                                action.minRank, actor, registry.handleOf(actor), tx.time, false,
                                if (action.secret) action.eligible else emptyList(), emptyMap(), emptySet(),
                                List(action.options.size) { 0 },
                            )
                        }
                        is OrgAction.Vote -> {
                            val poll = polls[action.pollId] ?: continue
                            if (poll.secret || poll.closedManually || tx.time > poll.closesAt) continue
                            if (!cur.can(actor, Perm.VOTE) || cur.rankOf(actor) < poll.minRank) continue
                            if (!validChoices(action.choices, poll)) continue
                            val votes = poll.votes + (actor to action.choices)
                            val tallies = MutableList(poll.options.size) { 0 }
                            votes.values.forEach { cs -> cs.forEach { tallies[it]++ } }
                            polls[poll.id] = poll.copy(votes = votes, tallies = tallies)
                        }
                        is OrgAction.ClosePoll -> {
                            val poll = polls[action.pollId] ?: continue
                            if (poll.creator != actor && !cur.isAdmin(actor)) continue
                            polls[poll.id] = poll.copy(closedManually = true)
                        }
                        is OrgAction.Ledger -> {
                            if (!cur.can(actor, Perm.EDIT_ACCOUNTS) || action.entryId in ledger) continue
                            val ct = runCatching { action.ct.unb64() }.getOrNull() ?: continue
                            val data = financeKeys[action.epoch].orEmpty()
                                .firstNotNullOfOrNull { SecretBox.open(it, ct, "fin|$orgId".utf8()) }
                                ?.let { decode(LedgerData.serializer(), it.decodeToString()) }
                                ?.let { d -> d.copy(files = d.files.filter { f -> f.chunks.all { it in msg.chunks } }) }
                            ledger[action.entryId] = LedgerEntryView(action.entryId, actor, registry.handleOf(actor), tx.time, action.epoch, data, false, "")
                        }
                        is OrgAction.VoidEntry -> {
                            val e = ledger[action.entryId] ?: continue
                            if (!cur.can(actor, Perm.EDIT_ACCOUNTS) || e.voided) continue
                            ledger[action.entryId] = e.copy(voided = true, voidReason = action.reason.take(500))
                        }
                        is OrgAction.FinanceAccess -> {
                            if (!cur.isAdmin(actor) && !cur.can(actor, Perm.EDIT_ACCOUNTS)) continue
                            financeAccess.getOrPut(action.epoch) { HashSet() } += action.members
                        }
                    }
                }
            }
        }
        if (founder == null && keys == null) return null
        return view()
    }

    private fun <T> decode(s: kotlinx.serialization.KSerializer<T>, json: String): T? =
        runCatching { PolisJson.decodeFromString(s, json) }.getOrNull()
}
