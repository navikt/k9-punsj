package no.nav.k9punsj.omsorgspengerutbetaling

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.convertValue
import no.nav.k9.kodeverk.dokument.Brevkode
import no.nav.k9.søknad.Søknad
import no.nav.k9.søknad.felles.Feil
import no.nav.k9punsj.akjonspunkter.AksjonspunktService
import no.nav.k9punsj.domenetjenester.MappeService
import no.nav.k9punsj.domenetjenester.PersonService
import no.nav.k9punsj.domenetjenester.SoknadService
import no.nav.k9punsj.felles.PunsjFagsakYtelseType
import no.nav.k9punsj.felles.dto.ArbeidsgiverMedArbeidsforholdId
import no.nav.k9punsj.felles.dto.JournalposterDto
import no.nav.k9punsj.felles.dto.MatchFagsakMedPeriode
import no.nav.k9punsj.felles.dto.Matchfagsak
import no.nav.k9punsj.felles.dto.OpprettNySøknad
import no.nav.k9punsj.felles.dto.PeriodeDto
import no.nav.k9punsj.felles.dto.SendSøknad
import no.nav.k9punsj.felles.dto.SøknadFeil
import no.nav.k9punsj.felles.dto.hentUtJournalposter
import no.nav.k9punsj.integrasjoner.k9sak.K9SakService
import no.nav.k9punsj.journalpost.JournalpostService
import no.nav.k9punsj.tilgangskontroll.azuregraph.IAzureGraphService
import no.nav.k9punsj.tilgangskontroll.abac.IPepClient
import no.nav.k9punsj.tilgangskontroll.harSendeInnTilgangTilPersoner
import no.nav.k9punsj.tilgangskontroll.harLesetilgangTilPersoner
import no.nav.k9punsj.tilgangskontroll.SøknadPersoner
import no.nav.k9punsj.felles.dto.SøknadEntitet
import com.fasterxml.jackson.databind.JsonNode
import no.nav.k9punsj.domenetjenester.UtkastEndretException
import no.nav.k9punsj.utils.ServerRequestUtils.søknadLocationUri
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.reactive.function.server.json

@Service
internal class OmsorgspengerutbetalingService(
    private val objectMapper: ObjectMapper,
    private val personService: PersonService,
    private val mappeService: MappeService,
    private val journalpostService: JournalpostService,
    private val azureGraphService: IAzureGraphService,
    private val soknadService: SoknadService,
    private val k9SakService: K9SakService,
    private val aksjonspunktService: AksjonspunktService,
    private val pepClient: IPepClient
) {

    private val logger: Logger = LoggerFactory.getLogger(OmsorgspengerutbetalingService::class.java)

    internal suspend fun henteMappe(norskIdent: String): ServerResponse {
        val person = personService.finnPersonVedNorskIdent(norskIdent = norskIdent)
        if (person != null) {
            val svarDto = mappeService.hentMappe(person = person)
                .tilOmsUtVisning(norskIdent)
            return ServerResponse
                .ok()
                .json()
                .bodyValueAndAwait(svarDto)
        }
        return ServerResponse
            .ok()
            .json()
            .bodyValueAndAwait(SvarOmsUtDto(norskIdent, PunsjFagsakYtelseType.OMSORGSPENGER.kode, listOf()))
    }

    internal suspend fun henteSøknad(søknadId: String): ServerResponse {
        val søknad = soknadService.hentSøknad(søknadId)

        return if (søknad == null) {
            ServerResponse
                .notFound()
                .buildAndAwait()
        } else {
            val søker = personService.finnPerson(søknad.søkerId)
            val identer = SøknadPersoner.alle(søker.norskIdent, lagredeRelaterteIdenter(søknad))
            if (!pepClient.harLesetilgangTilPersoner(identer, OmsorgspengerutbetalingRoutes.Urls.HenteSøknad)) {
                return ikkeTilgang()
            }
            ServerResponse
                .ok()
                .json()
                .bodyValueAndAwait(søknad.tilOmsUtvisning().copy(soekerId = søker.norskIdent))
        }
    }

    internal suspend fun nySøknad(request: ServerRequest, opprettNySøknad: OpprettNySøknad): ServerResponse {
        // setter riktig type der man jobber på en ukjent i utgangspunktet
        journalpostService.settFagsakYtelseType(PunsjFagsakYtelseType.OMSORGSPENGER, opprettNySøknad.journalpostId)

        val søknadEntitet = mappeService.førsteInnsendingOmsorgspengerutbetaling(
            nySøknad = opprettNySøknad
        )
        return ServerResponse
            .created(request.søknadLocationUri(søknadEntitet.søknadId))
            .json()
            .bodyValueAndAwait(søknadEntitet.tilOmsUtvisning())
    }

    internal suspend fun oppdaterEksisterendeSøknad(søknad: OmsorgspengerutbetalingSøknadDto): ServerResponse {
        val søknadEntitet = soknadService.hentSøknad(søknad.soeknadId) ?: throw NullPointerException()
        val søker = personService.finnPerson(søknadEntitet.søkerId)
        val identer = SøknadPersoner.alle(søker.norskIdent, lagredeRelaterteIdenter(søknadEntitet), innsendteRelaterteIdenter(søknad))
        if (!pepClient.harSendeInnTilgangTilPersoner(identer, OmsorgspengerutbetalingRoutes.Urls.OppdaterEksisterendeSøknad)) {
            return ikkeTilgang()
        }
        val søknadForSøker = søknad.copy(soekerId = søker.norskIdent)
        val saksbehandler = azureGraphService.hentIdentTilInnloggetBruker()

        val oppdatert = try {
            mappeService.utfyllendeInnsendingOmsUt(
                søknadEntitet = søknadEntitet,
                omsorgspengerutbetalingSøknadDto = søknadForSøker,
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
        if (!pepClient.harSendeInnTilgangTilPersoner(identer, OmsorgspengerutbetalingRoutes.Urls.SendEksisterendeSøknad) ||
            !SøknadPersoner.sammeSøkerVedInnsending(søker.norskIdent, sendSøknad, søknadEntitet)
        ) {
            return ikkeTilgang()
        }

        try {
            val søknad: OmsorgspengerutbetalingSøknadDto = objectMapper.convertValue(søknadEntitet.søknad!!)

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

            val eksisterendePerioder = if (søknad.erKorrigering!!) {
                logger.info("Korrigering av søknad. Henter eksisterende perioder for saksnummer: [${søknadEntitet.k9saksnummer}]")
                k9SakService.hentPerioderSomFinnesIK9ForSaksnummer(søknadEntitet.k9saksnummer!!)
            } else listOf()

            val (søknadK9Format, feilListe) = MapOmsUtTilK9Format(
                søknadId = søknad.soeknadId,
                journalpostIder = journalpostIder,
                dto = søknad,
                eksisterendePerioder = eksisterendePerioder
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
                brevkode = Brevkode.PAPIRSØKNAD_UTBETALING_OMS_AT, // TODO: Finn en måte å spesifisere hvilken brevkode det gjelder.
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

    internal suspend fun validerSøknad(soknadTilValidering: OmsorgspengerutbetalingSøknadDto): ServerResponse {
        val søknadEntitet = soknadService.hentSøknad(soknadTilValidering.soeknadId)
            ?: return ServerResponse
                .badRequest()
                .buildAndAwait()
        val søker = personService.finnPerson(søknadEntitet.søkerId)
        val identer = SøknadPersoner.alle(søker.norskIdent, lagredeRelaterteIdenter(søknadEntitet), innsendteRelaterteIdenter(soknadTilValidering))
        if (!pepClient.harSendeInnTilgangTilPersoner(identer, OmsorgspengerutbetalingRoutes.Urls.ValiderSøknad)) {
            return ikkeTilgang()
        }
        val søknadForSøker = soknadTilValidering.copy(soekerId = søker.norskIdent)

        val journalPoster = søknadEntitet.journalposter!!
        val journalposterDto: JournalposterDto = objectMapper.convertValue(journalPoster)

        val mapTilEksternFormat: Pair<Søknad, List<Feil>>?
        val eksisterendePerioder = if (søknadForSøker.erKorrigering!!) {
            logger.info("Korrigering av søknad. Henter eksisterende perioder for saksnummer: [${søknadEntitet.k9saksnummer}]")
            k9SakService.hentPerioderSomFinnesIK9ForSaksnummer(søknadEntitet.k9saksnummer!!)
        } else listOf()

        try {
            mapTilEksternFormat = MapOmsUtTilK9Format(
                søknadId = soknadTilValidering.soeknadId,
                journalpostIder = journalposterDto.journalposter,
                dto = søknadForSøker,
                eksisterendePerioder = eksisterendePerioder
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
                .bodyValueAndAwait(SøknadFeil(soknadTilValidering.soeknadId, feil))
        }

        return ServerResponse
            .status(HttpStatus.ACCEPTED)
            .json()
            .bodyValueAndAwait(søknad)
    }

    internal suspend fun hentArbeidsforholdIderFraK9Sak(matchFagsakMedPeriode: MatchFagsakMedPeriode): ServerResponse {
        val (arbeidsgiverMedArbeidsforholdId, feil) = k9SakService.hentArbeidsforholdIdFraInntektsmeldinger(
            søker = matchFagsakMedPeriode.brukerIdent,
            punsjFagsakYtelseType = PunsjFagsakYtelseType.OMSORGSPENGER,
            periodeDto = matchFagsakMedPeriode.periodeDto
        )

        return if (arbeidsgiverMedArbeidsforholdId != null) {
            ServerResponse
                .ok()
                .json()
                .bodyValueAndAwait(arbeidsgiverMedArbeidsforholdId)
        } else if (feil != null) {
            ServerResponse
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .json()
                .bodyValueAndAwait(feil)
        } else {
            ServerResponse
                .ok()
                .json()
                .bodyValueAndAwait(listOf<ArbeidsgiverMedArbeidsforholdId>())
        }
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
