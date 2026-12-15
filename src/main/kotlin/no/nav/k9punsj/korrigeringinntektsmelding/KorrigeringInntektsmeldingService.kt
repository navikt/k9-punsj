package no.nav.k9punsj.korrigeringinntektsmelding

import com.fasterxml.jackson.databind.JsonNode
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
import no.nav.k9punsj.felles.dto.OpprettNySøknad
import no.nav.k9punsj.felles.dto.SendSøknad
import no.nav.k9punsj.felles.dto.SøknadEntitet
import no.nav.k9punsj.felles.dto.SøknadFeil
import no.nav.k9punsj.felles.dto.hentUtJournalposter
import no.nav.k9punsj.integrasjoner.k9sak.K9SakService
import no.nav.k9punsj.journalpost.JournalpostService
import no.nav.k9punsj.omsorgspengerutbetaling.SvarOmsUtDto
import no.nav.k9punsj.omsorgspengerutbetaling.tilOmsUtVisning
import no.nav.k9punsj.omsorgspengerutbetaling.tilOmsUtvisning
import no.nav.k9punsj.tilgangskontroll.SøknadPersoner
import no.nav.k9punsj.tilgangskontroll.abac.IPepClient
import no.nav.k9punsj.tilgangskontroll.azuregraph.IAzureGraphService
import no.nav.k9punsj.tilgangskontroll.harLesetilgangTilPersoner
import no.nav.k9punsj.tilgangskontroll.harSendeInnTilgangTilPersoner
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
internal class KorrigeringInntektsmeldingService(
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

    private val logger: Logger = LoggerFactory.getLogger(KorrigeringInntektsmeldingService::class.java)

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
            if (!pepClient.harLesetilgangTilPersoner(identer, KorrigeringInntektsmeldingRoutes.Urls.HenteSøknad)) {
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

        val søknadEntitet = mappeService.førsteInnsendingKorrigeringIm(
            nySøknad = opprettNySøknad
        )
        return ServerResponse
            .created(request.søknadLocationUri(søknadEntitet.søknadId))
            .json()
            .bodyValueAndAwait(søknadEntitet.tilOmsUtvisning())
    }

    internal suspend fun oppdaterEksisterendeSøknad(søknad: KorrigeringInntektsmeldingDto): ServerResponse {
        val søknadEntitet = soknadService.hentSøknad(søknad.soeknadId) ?: throw NullPointerException()
        val søker = personService.finnPerson(søknadEntitet.søkerId)
        val identer = SøknadPersoner.alle(søker.norskIdent, lagredeRelaterteIdenter(søknadEntitet))
        if (!pepClient.harSendeInnTilgangTilPersoner(identer, KorrigeringInntektsmeldingRoutes.Urls.OppdaterEksisterendeSøknad)) {
            return ikkeTilgang()
        }
        val søknadForSøker = søknad.copy(soekerId = søker.norskIdent)
        val saksbehandler = azureGraphService.hentIdentTilInnloggetBruker()

        val oppdatert = try {
            mappeService.utfyllendeInnsendingOms(
                søknadEntitet = søknadEntitet,
                korrigeringInntektsmeldingDto = søknadForSøker,
                saksbehandler = saksbehandler
            )
        } catch (error: no.nav.k9punsj.domenetjenester.UtkastEndretException) {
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
        if (!pepClient.harSendeInnTilgangTilPersoner(identer, KorrigeringInntektsmeldingRoutes.Urls.SendEksisterendeSøknad) ||
            !SøknadPersoner.sammeSøkerVedInnsending(søker.norskIdent, sendSøknad, søknadEntitet)
        ) {
            return ikkeTilgang()
        }

        try {
            val søknad: KorrigeringInntektsmeldingDto = objectMapper.convertValue(søknadEntitet.søknad!!)

            val journalpostIder = journalpostService.kanSendesInn(søknadEntitet)
            if (journalpostIder.isEmpty()) {
                logger.error("Innsendingen må inneholde minst en journalpost som kan sendes inn.")
                return ServerResponse.badRequest()
                    .bodyValueAndAwait("Innsendingen må inneholde minst en journalpost som kan sendes inn.")
            }

            val (søknadK9Format, feilListe) = MapOmsTilK9Format(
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
                brevkode = Brevkode.FRAVÆRSKORRIGERING_IM_OMS,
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

    internal suspend fun validerSøknad(soknadTilValidering: KorrigeringInntektsmeldingDto): ServerResponse {
        val søknadEntitet = soknadService.hentSøknad(soknadTilValidering.soeknadId)
            ?: return ServerResponse
                .badRequest()
                .buildAndAwait()
        val søker = personService.finnPerson(søknadEntitet.søkerId)
        val identer = SøknadPersoner.alle(søker.norskIdent, lagredeRelaterteIdenter(søknadEntitet))
        if (!pepClient.harSendeInnTilgangTilPersoner(identer, KorrigeringInntektsmeldingRoutes.Urls.ValiderSøknad)) {
            return ikkeTilgang()
        }
        val søknadForSøker = soknadTilValidering.copy(soekerId = søker.norskIdent)

        val journalPoster = søknadEntitet.journalposter!!
        val journalposterDto: JournalposterDto = objectMapper.convertValue(journalPoster)
        val mapTilEksternFormat: Pair<Søknad, List<Feil>>?

        try {
            mapTilEksternFormat = MapOmsTilK9Format(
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

    // Korrigering og utbetaling deler lagring. Et lagret utkast kan derfor inneholde barn.
    private fun lagredeRelaterteIdenter(søknad: SøknadEntitet): List<String> =
        SøknadPersoner.identer(søknad.søknad?.let { objectMapper.valueToTree<JsonNode>(it) }, "barn")

    private suspend fun ikkeTilgang(): ServerResponse =
        ServerResponse.status(HttpStatus.FORBIDDEN).json()
            .bodyValueAndAwait("Du har ikke lov til og sende på denne personen")

    private fun utkastEndretErrorResponseException(cause: Throwable) =
        org.springframework.web.ErrorResponseException(
            HttpStatus.CONFLICT,
            org.springframework.http.ProblemDetail.forStatusAndDetail(
                HttpStatus.CONFLICT,
                "Søknaden ble endret. Hent søknaden på nytt."
            ),
            cause
        )

    @Deprecated("Skall flyttes til felles k9sak-route")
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
}
