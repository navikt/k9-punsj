package no.nav.k9punsj.tilgangskontroll.token

import no.nav.k9punsj.utils.objectMapper
import java.nio.charset.Charset
import java.util.Base64

data class IdToken(
    override val value: String
) : IIdToken {
    override val jwt: JWTToken = try {
        val split = value.split(".")
        val body = String(Base64.getDecoder().decode(split[1]), Charset.defaultCharset())
        objectMapper().readValue(body, JWTToken::class.java)
    } catch (cause: Throwable) {
        throw IdTokenInvalidFormatException(cause)
    }

    override fun erSaksbehandler(): Boolean = jwt.groups.any { s -> s == System.getenv("BRUKER_GRUPPE_ID_SAKSBEHANDLER")!! }
    override fun erVeileder(): Boolean = jwt.groups.any { s -> s == System.getenv("BRUKER_GRUPPE_ID_VEILEDER")!! }
    override fun harBasistilgang(): Boolean = erSaksbehandler() || erVeileder()
    override fun harHistoriskTilgang(): Boolean = System.getenv("BRUKER_GRUPPE_ID_HISTORISK_SAK")?.let { gruppeId ->
        jwt.groups.any { s -> s == gruppeId }
    } ?: false
    fun harGruppe(gruppeId: String?): Boolean = !gruppeId.isNullOrBlank() && jwt.groups.contains(gruppeId)
    override fun getNavIdent(): String = jwt.NAVident
    override fun getName(): String = jwt.name ?: jwt.NAVident
}
