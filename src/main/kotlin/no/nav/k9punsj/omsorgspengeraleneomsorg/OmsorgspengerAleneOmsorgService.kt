package no.nav.k9punsj.omsorgspengeraleneomsorg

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
import no.nav.k9punsj.felles.dto.OpprettNySøknad
import no.nav.k9punsj.felles.dto.SendSøknad
import no.nav.k9punsj.felles.dto.SøknadFeil
import no.nav.k9punsj.felles.dto.hentUtJournalposter
import no.nav.k9punsj.journalpost.JournalpostService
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
internal class OmsorgspengerAleneOmsorgService(
    private val objectMapper: ObjectMapper,
    private val mappeService: MappeService,
    private val personService: PersonService,
    private val azureGraphService: IAzureGraphService,
    private val journalpostService: JournalpostService,
    private val soknadService: SoknadService,
    private val aksjonspunktService: AksjonspunktService,
    private val pepClient: IPepClient
) {

    private val logger = LoggerFactory.getLogger(OmsorgspengerAleneOmsorgService::class.java)

    suspend fun henteMappe(norskIdent: String): ServerResponse {
        val person = personService.finnPersonVedNorskIdent(norskIdent)
        if (person != null) {
            val svarDto = mappeService.hentMappe(person = person)
                .tilOmsAOVisning(norskIdent)
            return ServerResponse
                .ok()
                .json()
                .bodyValueAndAwait(svarDto)
        }
        return ServerResponse
            .ok()
            .json()
            .bodyValueAndAwait(
                SvarOmsAODto(
                    søker = norskIdent,
                    fagsakTypeKode = PunsjFagsakYtelseType.OMSORGSPENGER_ALENE_OMSORGEN.kode,
                    søknader = listOf()
                )
            )
    }

    suspend fun henteSøknad(søknadId: String): ServerResponse {
        val søknad = soknadService.hentSøknad(søknadId)
            ?: return ServerResponse.notFound().buildAndAwait()
        val søker = personService.finnPerson(søknad.søkerId)
        val identer = SøknadPersoner.alle(søker.norskIdent, lagredeRelaterteIdenter(søknad))
        if (!pepClient.harLesetilgangTilPersoner(identer, OmsorgspengerAleneOmsorgRoutes.Urls.HenteSøknad)) {
            return ikkeTilgang()
        }

        return ServerResponse
            .ok()
            .json()
            .bodyValueAndAwait(søknad.tilOmsAOvisning().copy(soekerId = søker.norskIdent))
    }

    suspend fun nySøknad(request: ServerRequest, opprettNySøknad: OpprettNySøknad): ServerResponse {
        // setter riktig type der man jobber på en ukjent i utgangspunktet
        journalpostService.settFagsakYtelseType(
            ytelseType = PunsjFagsakYtelseType.OMSORGSPENGER_ALENE_OMSORGEN,
            journalpostId = opprettNySøknad.journalpostId
        )

        val søknadEntitet = mappeService.førsteInnsendingOmsAO(
            nySøknad = opprettNySøknad
        )
        return ServerResponse
            // TODO: Erstatt denne for o bli kvitt ServerRequest i service. (samme i alla ytelser)
            .created(request.søknadLocationUri(søknadEntitet.søknadId))
            .json()
            .bodyValueAndAwait(søknadEntitet.tilOmsAOvisning())
    }

    suspend fun oppdaterEksisterendeSøknad(søknad: OmsorgspengerAleneOmsorgSøknadDto): ServerResponse {
        val søknadEntitet = soknadService.hentSøknad(søknad.soeknadId) ?: throw NullPointerException()
        val søker = personService.finnPerson(søknadEntitet.søkerId)
        val identer = SøknadPersoner.alle(søker.norskIdent, lagredeRelaterteIdenter(søknadEntitet), innsendteRelaterteIdenter(søknad))
        if (!pepClient.harSendeInnTilgangTilPersoner(identer, OmsorgspengerAleneOmsorgRoutes.Urls.OppdaterEksisterendeSøknad)) {
            return ikkeTilgang()
        }
        val søknadForSøker = søknad.copy(soekerId = søker.norskIdent)
        val saksbehandler = azureGraphService.hentIdentTilInnloggetBruker()
        val oppdatert = try {
            mappeService.utfyllendeInnsendingOmsAO(
                søknadEntitet = søknadEntitet,
                dto = søknadForSøker,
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

    suspend fun sendEksisterendeSøknad(sendSøknad: SendSøknad): ServerResponse {
        val søknadEntitet = soknadService.hentSøknad(sendSøknad.soeknadId)
            ?: return ServerResponse.badRequest().buildAndAwait()

        val søker = personService.finnPerson(søknadEntitet.søkerId)
        val identer = SøknadPersoner.alle(søker.norskIdent, lagredeRelaterteIdenter(søknadEntitet))
        if (!pepClient.harSendeInnTilgangTilPersoner(identer, OmsorgspengerAleneOmsorgRoutes.Urls.SendEksisterendeSøknad) ||
            !SøknadPersoner.sammeSøkerVedInnsending(søker.norskIdent, sendSøknad, søknadEntitet)
        ) {
            return ikkeTilgang()
        }

        try {
            val søknad: OmsorgspengerAleneOmsorgSøknadDto =
                objectMapper.convertValue(søknadEntitet.søknad!!)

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
                    .bodyValueAndAwait("Innsendingen må inneholde minst en journalpost som kan sendes inn.")
            }

            val (søknadK9Format, feilListe) = MapOmsAOTilK9Format(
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
                brevkode = Brevkode.SØKNAD_OMS_UTVIDETRETT_AO,
                journalpostIder = journalpostIder
            )

            if (feil != null) {
                val (httpStatus, feilen) = feil
                return ServerResponse
                    .status(httpStatus)
                    .json()
                    .bodyValueAndAwait(feilen)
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

    suspend fun validerSøknad(soknadTilValidering: OmsorgspengerAleneOmsorgSøknadDto): ServerResponse {
        val søknadEntitet = soknadService.hentSøknad(soknadTilValidering.soeknadId)
            ?: return ServerResponse.badRequest().buildAndAwait()
        val søker = personService.finnPerson(søknadEntitet.søkerId)
        val identer = SøknadPersoner.alle(søker.norskIdent, lagredeRelaterteIdenter(søknadEntitet), innsendteRelaterteIdenter(soknadTilValidering))
        if (!pepClient.harSendeInnTilgangTilPersoner(identer, OmsorgspengerAleneOmsorgRoutes.Urls.ValiderSøknad)) {
            return ikkeTilgang()
        }
        val søknadForSøker = soknadTilValidering.copy(soekerId = søker.norskIdent)

        val journalPoster = søknadEntitet.journalposter!!
        val journalposterDto: JournalposterDto = objectMapper.convertValue(journalPoster)

        val mapTilEksternFormat: Pair<Søknad, List<Feil>>?

        try {
            mapTilEksternFormat = MapOmsAOTilK9Format(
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
        SøknadPersoner.identer(søknad.søknad?.let { objectMapper.valueToTree<JsonNode>(it) }, "barn")

    private fun innsendteRelaterteIdenter(søknad: Any): List<String> =
        SøknadPersoner.identer(objectMapper.valueToTree<JsonNode>(søknad), "barn")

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
