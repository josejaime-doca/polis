package net.polis.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Permisos dentro de una organización. */
@Serializable
enum class Perm(val label: String) {
    READ("Leer"),
    POST("Escribir en debates"),
    CREATE_DEBATE("Abrir mesas de debate"),
    MODERATE("Moderar debates"),
    MANAGE_MEMBERS("Gestionar miembros"),
    MANAGE_ROLES("Definir cargos"),
    CREATE_VOTE("Convocar votaciones"),
    VOTE("Votar"),
    VIEW_ACCOUNTS("Ver contabilidad"),
    EDIT_ACCOUNTS("Editar contabilidad"),
    CREATE_TICKET("Crear tickets"),
    MANAGE_TICKETS("Gestionar tickets"),
}

/** Cargo o rango. Un rango mayor puede gestionar a los de rango menor. */
@Serializable
data class Role(val id: String, val name: String, val rank: Int, val perms: Set<Perm>)

object RolePresets {
    private val ALL = Perm.entries.toSet()
    private fun r(id: String, name: String, rank: Int, vararg perms: Perm) = Role(id, name, rank, perms.toSet() + Perm.READ)

    val political: List<Role> = listOf(
        Role("presidencia", "Presidencia", 100, ALL),
        Role("secretaria_general", "Secretaría General", 90, ALL - Perm.MANAGE_ROLES),
        r("secretaria_organizacion", "Secretaría de Organización", 80,
            Perm.POST, Perm.CREATE_DEBATE, Perm.MODERATE, Perm.MANAGE_MEMBERS, Perm.CREATE_VOTE, Perm.VOTE,
            Perm.CREATE_TICKET, Perm.MANAGE_TICKETS),
        r("tesoreria", "Tesorería", 80,
            Perm.POST, Perm.VOTE, Perm.VIEW_ACCOUNTS, Perm.EDIT_ACCOUNTS, Perm.CREATE_TICKET, Perm.MANAGE_TICKETS),
        r("portavoz", "Portavoz", 70, Perm.POST, Perm.CREATE_DEBATE, Perm.VOTE, Perm.CREATE_TICKET),
        r("ejecutiva", "Comisión Ejecutiva", 60,
            Perm.POST, Perm.CREATE_DEBATE, Perm.CREATE_VOTE, Perm.VOTE, Perm.VIEW_ACCOUNTS, Perm.CREATE_TICKET),
        r("militante", "Militante", 30, Perm.POST, Perm.VOTE, Perm.CREATE_TICKET),
        r("simpatizante", "Simpatizante", 10, Perm.CREATE_TICKET),
    )

    val generic: List<Role> = listOf(
        Role("coordinacion", "Coordinación", 100, ALL),
        r("junta", "Junta", 70, Perm.POST, Perm.CREATE_DEBATE, Perm.MODERATE, Perm.MANAGE_MEMBERS,
            Perm.CREATE_VOTE, Perm.VOTE, Perm.VIEW_ACCOUNTS, Perm.CREATE_TICKET, Perm.MANAGE_TICKETS),
        r("miembro", "Miembro", 30, Perm.POST, Perm.VOTE, Perm.CREATE_TICKET),
        r("colaborador", "Colaborador", 10, Perm.CREATE_TICKET),
    )
}

/** Referencia a un archivo troceado y cifrado. Viaja siempre dentro de contenido cifrado. */
@Serializable
data class FileRef(
    val name: String,
    val mime: String,
    val size: Long,
    /** Clave del archivo (b64). Solo la conocen los miembros. */
    val key: String,
    val chunks: List<String>,
    val sha256: String,
)

// ---------- Cuerpos de las transacciones del tangle ----------

object TxKind {
    const val USER = "user"
    const val ORG = "org"
    const val GRANT = "grant"
    const val JOIN = "join"
    const val MSG = "msg"
}

/** Registro público de un @usuario. Autor: clave de identidad. */
@Serializable
data class RegisterUser(val handle: String, val boxPub: String)

/** Registro público de una #organización. Autor: seudónimo del fundador. */
@Serializable
data class CreateOrg(val orgId: String, val name: String, val orgBoxPub: String)

/** Reparto de claves: cajas selladas anónimas, una por destinatario. */
@Serializable
data class KeyGrant(val orgId: String, val epoch: Int, val boxes: List<String>)

/** Contenido de cada caja de [KeyGrant]. */
@Serializable
data class KeyMaterial(val orgId: String, val orgBoxPriv: String, val orgBoxPub: String, val keys: Map<Int, List<String>>)

/** Solicitud de ingreso, sellada para la clave de la organización. */
@Serializable
data class JoinRequest(val orgId: String, val sealed: String)

@Serializable
data class JoinInner(
    val identity: String,
    val boxPub: String,
    val handle: String,
    val pseudonym: String,
    val note: String,
    val sig: String = "",
) {
    fun signingBytes(orgId: String) = "polis-join|$orgId|$identity|$boxPub|$handle|$pseudonym|$note".utf8()
}

/** Mensaje interno de organización, cifrado con la clave del epoch indicado. */
@Serializable
data class OrgMsg(val orgId: String, val epoch: Int, val ct: String, val chunks: List<String> = emptyList())

@Serializable
data class InnerMsg(val identity: String, val action: OrgAction, val sig: String) {
    companion object {
        fun signingBytes(orgId: String, pseudonym: String, action: OrgAction) =
            ("polis-msg|$orgId|$pseudonym|" + PolisJson.encodeToString(OrgAction.serializer(), action)).utf8()
    }
}

@Serializable
sealed class OrgAction {
    @Serializable @SerialName("found")
    data class Found(val description: String, val roles: List<Role>, val founderRole: String) : OrgAction()

    @Serializable @SerialName("add")
    data class AddMember(val member: String, val boxPub: String, val roleId: String) : OrgAction()

    @Serializable @SerialName("role")
    data class SetRole(val member: String, val roleId: String) : OrgAction()

    @Serializable @SerialName("admin")
    data class SetAdmin(val member: String, val admin: Boolean) : OrgAction()

    @Serializable @SerialName("remove")
    data class RemoveMember(val member: String) : OrgAction()

    @Serializable @SerialName("defrole")
    data class DefineRole(val role: Role) : OrgAction()

    @Serializable @SerialName("debate")
    data class CreateDebate(val debateId: String, val title: String, val description: String) : OrgAction()

    @Serializable @SerialName("close")
    data class CloseDebate(val debateId: String) : OrgAction()

    @Serializable @SerialName("post")
    data class Post(val debateId: String, val text: String, val files: List<FileRef> = emptyList()) : OrgAction()
}
