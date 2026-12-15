package no.nav.k9punsj.tilgangskontroll

import no.nav.k9punsj.tilgangskontroll.abac.IPepClient
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.json

@Configuration
class InnloggetUtils(
    private val pepClient: IPepClient
) {

    internal suspend fun harInnloggetBrukerTilgangTilÅSendeInn(
        fnr: String,
        url: String
    ): ServerResponse? {
        return harInnloggetBrukerTilgangTilÅSendeInn(fnr, emptyList(), url)
    }

    internal suspend fun harInnloggetBrukerTilgangTilÅSendeInn(
        fnr: String,
        relaterte: Collection<String?>,
        url: String
    ): ServerResponse? {
        val saksbehandlerHarTilgang = fnr.isNotBlank() && pepClient.harSendeInnTilgangTilPersoner(SøknadPersoner.alle(fnr, relaterte), url)
        if (!saksbehandlerHarTilgang) {
            return ServerResponse
                .status(HttpStatus.FORBIDDEN)
                .json()
                .bodyValueAndAwait("Du har ikke lov til og sende på denne personen")
        }
        return null
    }

}
