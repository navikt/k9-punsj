package no.nav.k9punsj.omsorgspengermidlertidigalene

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.convertValue
import no.nav.k9.kodeverk.dokument.Brevkode
import no.nav.k9.søknad.Søknad
import no.nav.k9.søknad.felles.Feil
import no.nav.k9punsj.akjonspunkter.AksjonspunktService
import no.nav.k9punsj.domenetjenester.MappeService
import no.nav.k9punsj.domenetjenester.PersonService
import no.nav.k9punsj.domenetjenester.SoknadService
import no.nav.k9punsj.domenetjenester.UtkastEndretException
import no.nav.k9punsj.felles.PunsjFagsakYtelseType
import no.nav.k9punsj.felles.dto.JournalposterDto
import no.nav.k9punsj.felles.dto.SendSøknad
import no.nav.k9punsj.felles.dto.SøknadFeil
import no.nav.k9punsj.felles.dto.hentUtJournalposter
import no.nav.k9punsj.journalpost.JournalpostService
import no.nav.k9punsj.openapi.OasFeil
import no.nav.k9punsj.tilgangskontroll.azuregraph.IAzureGraphService
import no.nav.k9punsj.tilgangskontroll.abac.IPepClient
import no.nav.k9punsj.tilgangskontroll.harSendeInnTilgangTilPersoner
import no.nav.k9punsj.tilgangskontroll.harLesetilgangTilPersoner
import no.nav.k9punsj.tilgangskontroll.SøknadPersoner
import no.nav.k9punsj.felles.dto.SøknadEntitet
import com.fasterxml.jackson.databind.JsonNode
import no.nav.k9punsj.utils.ServerRequestUtils.søknadLocationUri
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.reactive.function.server.json

@Service
internal class OmsorgspengerMidlertidigAleneService(
    private val personService: PersonService,
    private val mappeService: MappeService,
    private val journalpostService: JournalpostService,
    private val azureGraphService: IAzureGraphService,
    private val soknadService: SoknadService,
    private val objectMapper: ObjectMapper,
    private val aksjonspunktService: AksjonspunktService,
    private val pepClient: IPepClient
) {

    private companion object {
        private val logger = LoggerFactory.getLogger(OmsorgspengerMidlertidigAleneService::class.java)
    }

    internal suspend fun henteMappe(norskIdent: String): ServerResponse {
        val person = personService.finnPersonVedNorskIdent(norskIdent)
        if (person != null) {
            val svarDto = mappeService.hentMappe(
                person = person
            ).tilOmsMAVisning(norskIdent)
            return ServerResponse
                .ok()
                .json()
                .bodyValueAndAwait(svarDto)
        }
        return ServerResponse
            .ok()
            .json()
            .bodyValueAndAwait(
                SvarOmsMADto(
                    norskIdent,
                    PunsjFagsakYtelseType.OMSORGSPENGER_MIDLERTIDIG_ALENE.kode,
                    listOf()
                )
            )
    }

    internal suspend fun henteSøknad(søknadId: String): ServerResponse {
        val søknad = soknadService.hentSøknad(søknadId)
            ?: return ServerResponse.notFound().buildAndAwait()
        val søker = personService.finnPerson(søknad.søkerId)
        val identer = SøknadPersoner.alle(søker.norskIdent, lagredeRelaterteIdenter(søknad))
        if (!pepClient.harLesetilgangTilPersoner(identer, OmsorgspengerMidlertidigAleneRoutes.Urls.HenteSøknad)) {
            return ikkeTilgang()
        }

        return ServerResponse
            .ok()
            .json()
            .bodyValueAndAwait(søknad.tilOmsMAvisning().copy(soekerId = søker.norskIdent))
    }

    internal suspend fun nySøknad(request: ServerRequest, nyOmsMASøknad: NyOmsMASøknad): ServerResponse {
        // setter riktig type der man jobber på en ukjent i utgangspunktet
        journalpostService.settFagsakYtelseType(
            ytelseType = PunsjFagsakYtelseType.OMSORGSPENGER_MIDLERTIDIG_ALENE,
            journalpostId = nyOmsMASøknad.journalpostId
        )

        val søknadEntitet = mappeService.førsteInnsendingOmsMA(
            nySøknad = nyOmsMASøknad
        )
        return ServerResponse
            .created(request.søknadLocationUri(søknadEntitet.søknadId))
            .json()
            .bodyValueAndAwait(søknadEntitet.tilOmsMAvisning())
    }

    internal suspend fun oppdaterEksisterendeSøknad(søknad: OmsorgspengerMidlertidigAleneSøknadDto): ServerResponse {
        val søknadEntitet = soknadService.hentSøknad(søknad.soeknadId) ?: throw NullPointerException()
        val søker = personService.finnPerson(søknadEntitet.søkerId)
        val identer = SøknadPersoner.alle(søker.norskIdent, lagredeRelaterteIdenter(søknadEntitet), innsendteRelaterteIdenter(søknad))
        if (!pepClient.harSendeInnTilgangTilPersoner(identer, OmsorgspengerMidlertidigAleneRoutes.Urls.OppdaterEksisterendeSøknad)) {
            return ikkeTilgang()
        }
        val søknadForSøker = søknad.copy(soekerId = søker.norskIdent)
        val saksbehandler = azureGraphService.hentIdentTilInnloggetBruker()

        val oppdatert = try {
            mappeService.utfyllendeInnsendingOmsMA(
                søknadEntitet = søknadEntitet,
                omsorgspengerMidlertidigAleneSøknadDto = søknadForSøker,
                saksbehandler = saksbehandler
            )
        } catch (error: UtkastEndretException) {
            throw utkastEndretErrorResponseException(error)
        } ?: return ServerResponse.badRequest().buildAndAwait()

        val (entitet, _) = oppdatert
        journalpostService.settKildeHvisIkkeFinnesFraFør(
            journalposter = hentUtJournalposter(entitet),
            aktørId = søker.aktørId
        )
        return ServerResponse
            .ok()
            .json()
            .bodyValueAndAwait(søknadForSøker)
    }

    internal suspend fun sendEksisterendeSøknad(sendSøknad: SendSøknad): ServerResponse {
        val søknadEntitet = soknadService.hentSøknad(sendSøknad.soeknadId)
            ?: return ServerResponse.badRequest().buildAndAwait()

        val søker = personService.finnPerson(søknadEntitet.søkerId)
        val identer = SøknadPersoner.alle(søker.norskIdent, lagredeRelaterteIdenter(søknadEntitet))
        if (!pepClient.harSendeInnTilgangTilPersoner(identer, OmsorgspengerMidlertidigAleneRoutes.Urls.SendEksisterendeSøknad) ||
            !SøknadPersoner.sammeSøkerVedInnsending(søker.norskIdent, sendSøknad, søknadEntitet)
        ) {
            return ikkeTilgang()
        }

        try {
            val søknad: OmsorgspengerMidlertidigAleneSøknadDto = objectMapper.convertValue(søknadEntitet.søknad!!)

            val journalPoster = søknadEntitet.journalposter!!
            val journalposterDto: JournalposterDto = objectMapper.convertValue(journalPoster)
            val journalpostIder = journalposterDto.journalposter.filter { journalpostId ->
                journalpostService.kanSendeInn(listOf(journalpostId)).also { kanSendesInn ->
                    if (!kanSendesInn) {
                        logger.warn("JournalpostId $journalpostId kan ikke sendes inn. Filtreres bort fra innsendingen.")
                    }
                }
            }.toMutableSet()

            if (journalpostIder.isEmpty()) {
                logger.error("Innsendingen må inneholde minst en journalpost som kan sendes inn.")
                return ServerResponse
                    .status(HttpStatus.CONFLICT)
                    .bodyValueAndAwait(OasFeil("Innsendingen må inneholde minst en journalpost som kan sendes inn."))
            }

            val (søknadK9Format, feilListe) = MapOmsMATilK9Format(
                søknadId = søknad.soeknadId,
                journalpostIder = journalpostIder,
                dto = søknad
            ).søknadOgFeil()

            if (feilListe.isNotEmpty()) {
                val feil = feilListe.map { feil ->
                    SøknadFeil.SøknadFeilDto(
                        feil.felt,
                        feil.feilkode,
                        feil.feilmelding
                    )
                }.toList()

                return ServerResponse
                    .status(HttpStatus.BAD_REQUEST)
                    .json()
                    .bodyValueAndAwait(SøknadFeil(sendSøknad.soeknadId, feil))
            }

            val feil = soknadService.opprettSakOgSendInnSøknad(
                søknad = søknadK9Format,
                brevkode = Brevkode.SØKNAD_OMS_UTVIDETRETT_MA,
                journalpostIder = journalpostIder
            )

            if (feil != null) {
                val (httpStatus, feilen) = feil
                return ServerResponse
                    .status(httpStatus)
                    .json()
                    .bodyValueAndAwait(OasFeil(feilen))
            }

            val ansvarligSaksbehandler = soknadService.hentSistEndretAvSaksbehandler(søknad.soeknadId)
            aksjonspunktService.settUtførtPåAltSendLukkOppgaveTilK9Los(
                journalpostId = journalpostIder,
                erSendtInn = true,
                ansvarligSaksbehandler = ansvarligSaksbehandler
            )

            return ServerResponse
                .accepted()
                .json()
                .bodyValueAndAwait(søknadK9Format)
        } catch (e: Exception) {
            return ServerResponse
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .json()
                .bodyValueAndAwait(e.localizedMessage)
        }
    }

    internal suspend fun validerSøknad(soknadTilValidering: OmsorgspengerMidlertidigAleneSøknadDto): ServerResponse {
        val søknadEntitet = soknadService.hentSøknad(soknadTilValidering.soeknadId)
            ?: return ServerResponse
                .badRequest()
                .buildAndAwait()
        val søker = personService.finnPerson(søknadEntitet.søkerId)
        val identer = SøknadPersoner.alle(søker.norskIdent, lagredeRelaterteIdenter(søknadEntitet), innsendteRelaterteIdenter(soknadTilValidering))
        if (!pepClient.harSendeInnTilgangTilPersoner(identer, OmsorgspengerMidlertidigAleneRoutes.Urls.ValiderSøknad)) {
            return ikkeTilgang()
        }
        val søknadForSøker = soknadTilValidering.copy(soekerId = søker.norskIdent)

        val journalPoster = søknadEntitet.journalposter!!
        val journalposterDto: JournalposterDto = objectMapper.convertValue(journalPoster)

        val mapTilEksternFormat: Pair<Søknad, List<Feil>>?

        try {
            mapTilEksternFormat = MapOmsMATilK9Format(
                søknadId = soknadTilValidering.soeknadId,
                journalpostIder = journalposterDto.journalposter,
                dto = søknadForSøker
            ).søknadOgFeil()
        } catch (e: Exception) {
            return ServerResponse
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .json()
                .bodyValueAndAwait(e.localizedMessage)
        }
        val (søknad, feilListe) = mapTilEksternFormat
        if (feilListe.isNotEmpty()) {
            val feil = feilListe.map { feil ->
                SøknadFeil.SøknadFeilDto(
                    feil.felt,
                    feil.feilkode,
                    feil.feilmelding
                )
            }.toList()

            return ServerResponse
                .status(HttpStatus.BAD_REQUEST)
                .json()
                .bodyValueAndAwait(SøknadFeil(søknadForSøker.soeknadId, feil))
        }
        return ServerResponse
            .status(HttpStatus.ACCEPTED)
            .json()
            .bodyValueAndAwait(søknad)
    }

    private fun lagredeRelaterteIdenter(søknad: SøknadEntitet): List<String> =
        SøknadPersoner.identer(søknad.søknad?.let { objectMapper.valueToTree<JsonNode>(it) }, "barn", "annenForelder")

    private fun innsendteRelaterteIdenter(søknad: Any): List<String> =
        SøknadPersoner.identer(objectMapper.valueToTree<JsonNode>(søknad), "barn", "annenForelder")

    private suspend fun ikkeTilgang(): ServerResponse =
        ServerResponse.status(HttpStatus.FORBIDDEN).json()
            .bodyValueAndAwait("Du har ikke lov til og sende på denne personen")

    private fun utkastEndretErrorResponseException(cause: Throwable) =
        org.springframework.web.ErrorResponseException(
            HttpStatus.CONFLICT,
            org.springframework.http.ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "Søknaden ble endret. Hent søknaden på nytt."),
            cause
        )
}
