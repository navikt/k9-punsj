package no.nav.k9punsj.tilgangskontroll

import com.fasterxml.jackson.databind.JsonNode
import no.nav.k9punsj.felles.dto.SendSøknad
import no.nav.k9punsj.felles.dto.SøknadEntitet
import no.nav.k9punsj.tilgangskontroll.abac.IPepClient

internal object SøknadPersoner {

    fun sammeSøkerVedInnsending(lagretIdent: String, innsending: SendSøknad, utkast: SøknadEntitet): Boolean =
        innsending.norskIdent == lagretIdent && utkast.søknad?.get("soekerId") == lagretIdent

    fun identer(søknad: JsonNode?, vararg felter: String): List<String> {
        if (søknad == null || søknad.isNull || søknad.isMissingNode) return emptyList()
        return felter.flatMap { felt -> identerIFelt(søknad.get(felt)) }
    }

    fun alle(søker: String?, vararg relaterte: Collection<String?>): List<String> {
        check(!søker.isNullOrBlank()) { "Søker mangler ved autorisasjon" }
        return (listOf(søker) + relaterte.flatMap { it }.filterNotNull().filter { it.isNotBlank() }).distinct()
    }

    private fun identerIFelt(node: JsonNode?): List<String> = when {
        node == null || node.isNull -> emptyList()
        node.isArray -> node.flatMap { identerIFelt(it) }
        node.isObject -> identFraObjekt(node)
        else -> throw IllegalStateException("Uventet format på person i søknaden")
    }

    private fun identFraObjekt(node: JsonNode): List<String> {
        val ident = node.get("norskIdent")
        return when {
            ident == null || ident.isNull -> emptyList()
            ident.isTextual -> listOf(ident.asText()).filter { it.isNotBlank() }
            else -> throw IllegalStateException("Uventet format på person i søknaden")
        }
    }
}

internal suspend fun IPepClient.harLesetilgangTilPersoner(identer: List<String>, url: String): Boolean =
    if (identer.size == 1) harLesetilgang(identer.single(), url) else harLesetilgang(identer, identer, url)

internal suspend fun IPepClient.harSendeInnTilgangTilPersoner(identer: List<String>, url: String): Boolean =
    if (identer.size == 1) harSendeInnTilgang(identer.single(), url) else harSendeInnTilgang(identer, identer, url)
