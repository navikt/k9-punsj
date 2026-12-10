package no.nav.k9punsj.journalpost

import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import no.nav.k9punsj.akjonspunkter.AksjonspunktRepository
import no.nav.k9punsj.akjonspunkter.AksjonspunktService
import no.nav.k9punsj.akjonspunkter.VentLosIdentiteter
import no.nav.k9punsj.domenetjenester.PersonService
import no.nav.k9punsj.domenetjenester.SoknadService
import no.nav.k9punsj.felles.IkkeTilgang
import no.nav.k9punsj.felles.dto.Person
import no.nav.k9punsj.felles.dto.SøknadEntitet
import no.nav.k9punsj.integrasjoner.dokarkiv.DokarkivGateway
import no.nav.k9punsj.integrasjoner.dokarkiv.SafDtos
import no.nav.k9punsj.integrasjoner.gosys.GosysService
import no.nav.k9punsj.integrasjoner.k9sak.K9SakService
import no.nav.k9punsj.integrasjoner.pdl.IdentPdl
import no.nav.k9punsj.integrasjoner.pdl.PdlResponse
import no.nav.k9punsj.integrasjoner.pdl.PdlService
import no.nav.k9punsj.journalpost.dto.JournalpostInfo
import no.nav.k9punsj.journalpost.dto.PunsjJournalpost
import no.nav.k9punsj.sak.SakService
import no.nav.k9punsj.tilgangskontroll.AuthenticationHandler
import no.nav.k9punsj.tilgangskontroll.InnloggetUtils
import no.nav.k9punsj.tilgangskontroll.abac.IPepClient
import no.nav.k9punsj.tilgangskontroll.azuregraph.IAzureGraphService
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import java.time.LocalDateTime
import java.util.Base64
import java.util.UUID

private const val DRIFT_GRUPPE = "00000000-0000-0000-0000-0000000000d1"
private const val ANNEN_GRUPPE = "00000000-0000-0000-0000-0000000000a1"

private fun tokenMedGrupper(vararg grupper: String): String {
    val body = """{"aud":"a","iss":"i","iat":1,"nbf":1,"exp":2,"azp":"a","groups":[${
        grupper.joinToString(",") { "\"$it\"" }
    }],"name":"Test","oid":"o","scp":"s","sub":"s","NAVident":"Z000000"}"""
    val enc = { s: String -> Base64.getEncoder().encodeToString(s.toByteArray()).replace("=", "") }
    return "Bearer ${enc("h")}.${enc(body)}.sig"
}

private fun passthroughAuthenticationHandler() = mockk<AuthenticationHandler> {
    coEvery { authenticatedRequest(any(), any(), any(), any()) } coAnswers {
        val operation = arg<suspend (ServerRequest) -> ServerResponse>(3)
        operation(arg(0))
    }
}

internal class JournalpostDriftTilgangTest {
    private val journalpostId = "1234"
    private val journalpostService = mockk<JournalpostService>()
    private val aksjonspunktService = mockk<AksjonspunktService>(relaxed = true)
    private val azureGraphService = mockk<IAzureGraphService>()
    private val aksjonspunktRepository = mockk<AksjonspunktRepository>()
    private val safJournalpost = mockk<SafDtos.Journalpost>()

    private fun client(driftGruppeId: String? = DRIFT_GRUPPE): WebTestClient {
        val routes = JournalpostDriftRoutes(
            authenticationHandler = passthroughAuthenticationHandler(),
            journalpostService = journalpostService,
            aksjonspunktService = aksjonspunktService,
            aksjonspunktRepository = aksjonspunktRepository,
            dokarkivGateway = mockk<DokarkivGateway>(),
            azureGraphService = azureGraphService,
            driftGruppeId = driftGruppeId,
        )
        return WebTestClient.bindToRouterFunction(routes.JournalpostDriftRoutes()).build()
    }

    @BeforeEach
    fun setUp() {
        clearMocks(journalpostService, aksjonspunktService, azureGraphService, aksjonspunktRepository, safJournalpost)
        coEvery { azureGraphService.hentEnhetForInnloggetBruker() } returns "4403"
        coEvery { journalpostService.hentHvisJournalpostMedIder(listOf(journalpostId)) } returns mapOf(punsjJournalpost() to false)
        coEvery { journalpostService.hentSafJournalPost(journalpostId) } returns safJournalpost
        every { safJournalpost.journalstatus } returns "FERDIGSTILT"
        every { safJournalpost.erFerdigstilt } returns true
        coEvery { journalpostService.settAlleTilFerdigBehandlet(any()) } returns Unit
        coEvery { aksjonspunktService.settUtførtPåAltSendLukkOppgaveTilK9Los(any<Collection<String>>(), any(), any()) } returns Unit
        coEvery { aksjonspunktRepository.hentAlleAksjonspunkter(journalpostId) } returns emptyList()
        coEvery { journalpostService.hentHvisJournalpostMedId(journalpostId) } returns punsjJournalpost()
        coEvery { journalpostService.kanSendeInn(listOf(journalpostId)) } returns true
        coEvery { journalpostService.settTilFerdig(any(), any(), any(), any(), any()) } returns (HttpStatus.OK to null)
    }

    private fun lukk(client: WebTestClient, authorization: String?) = client.get()
        .uri("/api/journalpost/lukkDebugg/$journalpostId")
        .apply { if (authorization != null) header("Authorization", authorization) }
        .accept(MediaType.APPLICATION_JSON)
        .exchange()

    private fun verifyIngenEndring() {
        coVerify(exactly = 0) { journalpostService.settTilFerdig(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { aksjonspunktService.settUtførtPåAltSendLukkOppgaveTilK9Los(any<String>(), any(), any()) }
        coVerify(exactly = 0) { journalpostService.hentHvisJournalpostMedId(any()) }
        coVerify(exactly = 0) { azureGraphService.hentEnhetForInnloggetBruker() }
    }

    @Test
    fun `drift kan lukke journalpost`() {
        lukk(client(), tokenMedGrupper(ANNEN_GRUPPE, DRIFT_GRUPPE)).expectStatus().isOk

        coVerify(exactly = 1) { aksjonspunktService.settUtførtPåAltSendLukkOppgaveTilK9Los(journalpostId, false, null) }
        coVerify(exactly = 1) { journalpostService.settTilFerdig(journalpostId, false, "4403", null, null) }
    }

    @Test
    fun `bruker uten driftgruppe får 403 og ingenting endres`() {
        lukk(client(), tokenMedGrupper(ANNEN_GRUPPE)).expectStatus().isForbidden

        verifyIngenEndring()
    }

    @Test
    fun `manglende konfigurert driftgruppe avviser alle`() {
        lukk(client(driftGruppeId = ""), tokenMedGrupper(DRIFT_GRUPPE, "")).expectStatus().isForbidden
        lukk(client(driftGruppeId = null), tokenMedGrupper(DRIFT_GRUPPE)).expectStatus().isForbidden

        verifyIngenEndring()
    }

    private fun lukkBulk(client: WebTestClient, authorization: String) = client.post()
        .uri("/api/journalpost/lukkDebugg")
        .header("Authorization", authorization)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue("""{"journalpostIder":["$journalpostId"]}""")
        .exchange()

    private fun lukkLosOppgave(client: WebTestClient, authorization: String) = client.get()
        .uri("/api/journalpost/lukk/losoppgave/$journalpostId")
        .header("Authorization", authorization)
        .accept(MediaType.APPLICATION_JSON)
        .exchange()

    private fun verifyIngenTilstandsendringEllerLosOppdatering() {
        coVerify(exactly = 0) { journalpostService.settAlleTilFerdigBehandlet(any()) }
        coVerify(exactly = 0) { journalpostService.settTilFerdig(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { aksjonspunktService.settUtførtPåAltSendLukkOppgaveTilK9Los(any<Collection<String>>(), any(), any()) }
        coVerify(exactly = 0) { aksjonspunktService.settUtførtPåAltSendLukkOppgaveTilK9Los(any<String>(), any(), any()) }
        coVerify(exactly = 0) { journalpostService.hentHvisJournalpostMedIder(any()) }
        coVerify(exactly = 0) { journalpostService.hentHvisJournalpostMedId(any()) }
        coVerify(exactly = 0) { journalpostService.hentSafJournalPost(any()) }
        coVerify(exactly = 0) { aksjonspunktRepository.hentAlleAksjonspunkter(any()) }
    }

    @Test
    fun `drift kan lukke journalposter samlet`() {
        lukkBulk(client(), tokenMedGrupper(ANNEN_GRUPPE, DRIFT_GRUPPE)).expectStatus().isOk

        coVerify(exactly = 1) { aksjonspunktService.settUtførtPåAltSendLukkOppgaveTilK9Los(setOf(journalpostId), false, null) }
        coVerify(exactly = 1) { journalpostService.settAlleTilFerdigBehandlet(listOf(journalpostId)) }
    }

    @Test
    fun `samlet lukking beholder SAF-statussjekken for drift`() {
        every { safJournalpost.journalstatus } returns "MOTTATT"

        lukkBulk(client(), tokenMedGrupper(DRIFT_GRUPPE)).expectStatus().isBadRequest

        coVerify(exactly = 0) { journalpostService.settAlleTilFerdigBehandlet(any()) }
        coVerify(exactly = 0) { aksjonspunktService.settUtførtPåAltSendLukkOppgaveTilK9Los(any<Collection<String>>(), any(), any()) }
    }

    @Test
    fun `samlet lukking uten driftgruppe gir 403 og ingenting endres`() {
        lukkBulk(client(), tokenMedGrupper(ANNEN_GRUPPE)).expectStatus().isForbidden
        lukkBulk(client(driftGruppeId = ""), tokenMedGrupper(DRIFT_GRUPPE, "")).expectStatus().isForbidden
        lukkBulk(client(driftGruppeId = null), tokenMedGrupper(DRIFT_GRUPPE)).expectStatus().isForbidden

        verifyIngenTilstandsendringEllerLosOppdatering()
    }

    @Test
    fun `drift kan lukke los-oppgave`() {
        every { safJournalpost.erFerdigstilt } returns true
        coEvery { journalpostService.kanSendeInn(listOf(journalpostId)) } returns false

        lukkLosOppgave(client(), tokenMedGrupper(ANNEN_GRUPPE, DRIFT_GRUPPE)).expectStatus().isOk

        coVerify(exactly = 1) { aksjonspunktService.settUtførtPåAltSendLukkOppgaveTilK9Los(journalpostId, true, null) }
    }

    @Test
    fun `lukking av los-oppgave beholder SAF-statussjekken for drift`() {
        every { safJournalpost.erFerdigstilt } returns false

        lukkLosOppgave(client(), tokenMedGrupper(DRIFT_GRUPPE)).expectStatus().isBadRequest

        coVerify(exactly = 0) { aksjonspunktService.settUtførtPåAltSendLukkOppgaveTilK9Los(any<String>(), any(), any()) }
    }

    @Test
    fun `lukking av los-oppgave uten driftgruppe gir 403 og ingenting endres`() {
        lukkLosOppgave(client(), tokenMedGrupper(ANNEN_GRUPPE)).expectStatus().isForbidden
        lukkLosOppgave(client(driftGruppeId = ""), tokenMedGrupper(DRIFT_GRUPPE, "")).expectStatus().isForbidden
        lukkLosOppgave(client(driftGruppeId = null), tokenMedGrupper(DRIFT_GRUPPE)).expectStatus().isForbidden

        verifyIngenTilstandsendringEllerLosOppdatering()
    }
}

internal class SettPåVentTilgangTest {
    private val journalpostId = "5678"
    private val søknadId = "11111111-1111-1111-1111-111111111111"
    private val fnr = "11111111111"
    private val aktørId = "2222222222222"

    private val journalpostService = mockk<JournalpostService>()
    private val aksjonspunktService = mockk<AksjonspunktService>(relaxed = true)
    private val pdlService = mockk<PdlService>()
    private val søknadService = mockk<SoknadService>()
    private val pepClient = mockk<IPepClient>()
    private val personService = mockk<PersonService>()
    private val annenSøkerFnr = "33333333333"
    private val barnFnr = "44444444444"

    private fun client(): WebTestClient {
        val routes = JournalpostRoutes(
            authenticationHandler = passthroughAuthenticationHandler(),
            journalpostService = journalpostService,
            journalpostkopieringService = mockk<JournalpostkopieringService>(),
            pdlService = pdlService,
            personService = personService,
            søknadService = søknadService,
            aksjonspunktService = aksjonspunktService,
            pepClient = pepClient,
            gosysService = mockk<GosysService>(),
            sakService = mockk<SakService>(),
            k9SakService = mockk<K9SakService>(),
            azureGraphService = mockk<IAzureGraphService>(),
            innlogget = InnloggetUtils(pepClient),
            ferdigstillGosysoppgaveEnabled = false,
        )
        return WebTestClient.bindToRouterFunction(routes.JournalpostRoutes()).build()
    }

    @BeforeEach
    fun setUp() {
        clearMocks(journalpostService, aksjonspunktService, pdlService, søknadService, pepClient, personService)
        coEvery { personService.finnPerson("person-1") } returns Person("person-1", fnr, aktørId)
        coEvery { pepClient.erSaksbehandler() } returns true
        coEvery { pepClient.harSendeInnTilgang(fnr, any()) } returns true
        coEvery { journalpostService.hentJournalpostInfo(journalpostId) } returns info(norskIdent = fnr)
        coEvery { journalpostService.hent(journalpostId) } returns lokalJournalpost(null)
        coEvery { søknadService.hentSøknad(søknadId) } returns søknad(journalposter = listOf(journalpostId))
    }

    private fun vent(søknadId: String? = null) = client().post()
        .uri("/api/journalpost/vent/$journalpostId")
        .header("Authorization", tokenMedGrupper(ANNEN_GRUPPE))
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(if (søknadId == null) """{}""" else """{"soeknadId":"$søknadId"}""")
        .exchange()

    private fun verifyIngenEndring() {
        coVerify(exactly = 0) { aksjonspunktService.settPåVentOgSendTilLos(any(), any()) }
    }

    @Test
    fun `saksbehandler med tilgang kan sette på vent`() {
        vent().expectStatus().isOk

        coVerify(exactly = 1) { aksjonspunktService.settPåVentOgSendTilLos(journalpostId, null) }
    }

    @Test
    fun `saksbehandler med tilgang kan sette på vent med tilhørende søknad`() {
        vent(søknadId).expectStatus().isOk

        coVerify(exactly = 1) { aksjonspunktService.settPåVentOgSendTilLos(journalpostId, VentLosIdentiteter(aktørId, null)) }
        coVerify(exactly = 1) { søknadService.hentSøknad(søknadId) }
        coVerify(exactly = 1) { personService.finnPerson("person-1") }
    }

    @Test
    fun `søker i søknaden kan avvike fra journalpostens bruker når saksbehandler har tilgang til begge`() {
        coEvery { søknadService.hentSøknad(søknadId) } returns søknad(søkerId = "person-2", journalposter = listOf(journalpostId))
        coEvery { personService.finnPerson("person-2") } returns Person("person-2", annenSøkerFnr, "5555555555555")
        coEvery { pepClient.harSendeInnTilgang(annenSøkerFnr, any()) } returns true

        vent(søknadId).expectStatus().isOk

        coVerify(exactly = 1) { pepClient.harSendeInnTilgang(fnr, any()) }
        coVerify(exactly = 1) { pepClient.harSendeInnTilgang(annenSøkerFnr, any()) }
        coVerify(exactly = 1) {
            aksjonspunktService.settPåVentOgSendTilLos(journalpostId, VentLosIdentiteter("5555555555555", null))
        }
    }

    @Test
    fun `uten tilgang til søker i søknaden får 403 og ingenting endres`() {
        coEvery { søknadService.hentSøknad(søknadId) } returns søknad(søkerId = "person-2", journalposter = listOf(journalpostId))
        coEvery { personService.finnPerson("person-2") } returns Person("person-2", annenSøkerFnr, "5555555555555")
        coEvery { pepClient.harSendeInnTilgang(annenSøkerFnr, any()) } returns false

        vent(søknadId).expectStatus().isForbidden

        verifyIngenEndring()
    }

    @Test
    fun `uten tilgang til barn i søknaden får 403 og ingenting endres`() {
        coEvery { søknadService.hentSøknad(søknadId) } returns søknad(
            journalposter = listOf(journalpostId),
            søknadInnhold = søknadMedBarn(barnFnr)
        )
        coEvery { pepClient.harSendeInnTilgang(barnFnr, any()) } returns false

        vent(søknadId).expectStatus().isForbidden

        verifyIngenEndring()
    }

    @Test
    fun `barnId på søknaden sjekkes ikke og brukes ikke i LOS-identitetene`() {
        coEvery { søknadService.hentSøknad(søknadId) } returns søknad(journalposter = listOf(journalpostId), barnId = "person-3")

        vent(søknadId).expectStatus().isOk

        coVerify(exactly = 0) { personService.finnPerson("person-3") }
        coVerify(exactly = 1) { aksjonspunktService.settPåVentOgSendTilLos(journalpostId, VentLosIdentiteter(aktørId, null)) }
    }

    @Test
    fun `tilgang til søker og barn i søknaden gir ok`() {
        coEvery { søknadService.hentSøknad(søknadId) } returns søknad(
            journalposter = listOf(journalpostId),
            søknadInnhold = søknadMedBarn(barnFnr)
        )
        coEvery { pepClient.harSendeInnTilgang(barnFnr, any()) } returns true

        vent(søknadId).expectStatus().isOk

        coVerify(exactly = 1) { pepClient.harSendeInnTilgang(barnFnr, any()) }
        coVerify(exactly = 1) { aksjonspunktService.settPåVentOgSendTilLos(journalpostId, VentLosIdentiteter(aktørId, barnFnr)) }
    }

    @Test
    fun `søker i søknaden som ikke kan slås opp gir 403 og ingenting endres`() {
        coEvery { søknadService.hentSøknad(søknadId) } returns søknad(søkerId = "person-9", journalposter = listOf(journalpostId))
        coEvery { personService.finnPerson("person-9") } throws NullPointerException()

        vent(søknadId).expectStatus().isForbidden

        verifyIngenEndring()
    }

    @Test
    fun `oppgitt søknad som ikke finnes setter på vent uten søknad og slår ikke opp på nytt`() {
        coEvery { søknadService.hentSøknad(søknadId) } returns null

        vent(søknadId).expectStatus().isOk

        coVerify(exactly = 1) { søknadService.hentSøknad(søknadId) }
        coVerify(exactly = 0) { personService.finnPerson(any()) }
        coVerify(exactly = 1) { pepClient.harSendeInnTilgang(fnr, any()) }
        coVerify(exactly = 1) { aksjonspunktService.settPåVentOgSendTilLos(journalpostId, null) }
    }

    private fun lokalJournalpost(lokalAktørId: String?) = PunsjJournalpost(
        uuid = UUID.randomUUID(),
        journalpostId = journalpostId,
        aktørId = lokalAktørId
    )

    private fun lokalAktørErAnnenPerson(): String {
        val lokalAktørId = "7777777777777"
        coEvery { journalpostService.hent(journalpostId) } returns lokalJournalpost(lokalAktørId)
        coEvery { pdlService.identifikatorMedAktørId(lokalAktørId) } returns pdlResponse(annenSøkerFnr)
        coEvery { pepClient.harSendeInnTilgang(annenSøkerFnr, any()) } returns true
        return lokalAktørId
    }

    @Test
    fun `lokal aktør som avviker fra SAF-bruker gir ok når saksbehandler har tilgang til begge uten søknadId`() {
        val lokalAktørId = lokalAktørErAnnenPerson()

        vent().expectStatus().isOk

        coVerify(exactly = 1) { pepClient.harSendeInnTilgang(fnr, any()) }
        coVerify(exactly = 1) { pepClient.harSendeInnTilgang(annenSøkerFnr, any()) }
        coVerify(exactly = 1) { aksjonspunktService.settPåVentOgSendTilLos(journalpostId, VentLosIdentiteter(lokalAktørId, null)) }
    }

    @Test
    fun `lokal aktør som avviker fra SAF-bruker gir ok når saksbehandler har tilgang til begge med ukjent søknadId`() {
        val lokalAktørId = lokalAktørErAnnenPerson()
        coEvery { søknadService.hentSøknad(søknadId) } returns null

        vent(søknadId).expectStatus().isOk

        coVerify(exactly = 1) { søknadService.hentSøknad(søknadId) }
        coVerify(exactly = 1) { pepClient.harSendeInnTilgang(annenSøkerFnr, any()) }
        coVerify(exactly = 1) { aksjonspunktService.settPåVentOgSendTilLos(journalpostId, VentLosIdentiteter(lokalAktørId, null)) }
    }

    @Test
    fun `uten tilgang til lokal aktør gir 403 og ingen LOS-oppdatering uten søknadId`() {
        lokalAktørErAnnenPerson()
        coEvery { pepClient.harSendeInnTilgang(annenSøkerFnr, any()) } returns false

        vent().expectStatus().isForbidden

        verifyIngenEndring()
    }

    @Test
    fun `uten tilgang til lokal aktør gir 403 og ingen LOS-oppdatering med ukjent søknadId`() {
        lokalAktørErAnnenPerson()
        coEvery { pepClient.harSendeInnTilgang(annenSøkerFnr, any()) } returns false
        coEvery { søknadService.hentSøknad(søknadId) } returns null

        vent(søknadId).expectStatus().isForbidden

        verifyIngenEndring()
    }

    @Test
    fun `lokal aktør som ikke kan slås opp gir 403 og ingen LOS-oppdatering`() {
        coEvery { journalpostService.hent(journalpostId) } returns lokalJournalpost("7777777777777")
        coEvery { pdlService.identifikatorMedAktørId("7777777777777") } returns null

        vent().expectStatus().isForbidden

        verifyIngenEndring()
    }

    @Test
    fun `lokal aktør lik SAF-bruker sjekkes ikke på nytt`() {
        coEvery { journalpostService.hent(journalpostId) } returns lokalJournalpost(aktørId)
        coEvery { pdlService.identifikatorMedAktørId(aktørId) } returns pdlResponse(fnr)

        vent().expectStatus().isOk

        coVerify(exactly = 1) { pepClient.harSendeInnTilgang(fnr, any()) }
        coVerify(exactly = 1) { aksjonspunktService.settPåVentOgSendTilLos(journalpostId, VentLosIdentiteter(aktørId, null)) }
    }

    @Test
    fun `uten saksbehandlerrolle får 403 og ingenting endres`() {
        coEvery { pepClient.erSaksbehandler() } returns false

        vent().expectStatus().isForbidden

        verifyIngenEndring()
        coVerify(exactly = 0) { journalpostService.hentJournalpostInfo(any()) }
    }

    @Test
    fun `uten tilgang til journalpostens bruker får 403 og ingenting endres`() {
        coEvery { pepClient.harSendeInnTilgang(fnr, any()) } returns false

        vent().expectStatus().isForbidden

        verifyIngenEndring()
    }

    @Test
    fun `SAF nekter tilgang gir 403 og ingenting endres`() {
        coEvery { journalpostService.hentJournalpostInfo(journalpostId) } throws IkkeTilgang("nei")

        vent().expectStatus().isForbidden

        verifyIngenEndring()
    }

    @Test
    fun `journalpost som ikke finnes gir 404 og ingenting endres`() {
        coEvery { journalpostService.hentJournalpostInfo(journalpostId) } returns null

        vent().expectStatus().isNotFound

        verifyIngenEndring()
    }

    @Test
    fun `søknad som tilhører en annen journalpost gir 403 og ingenting endres`() {
        coEvery { søknadService.hentSøknad(søknadId) } returns søknad(journalposter = listOf("9999"))

        vent(søknadId).expectStatus().isForbidden

        verifyIngenEndring()
    }

    @Test
    fun `søknad uten journalposter gir 403 og ingenting endres`() {
        coEvery { søknadService.hentSøknad(søknadId) } returns søknad(journalposter = null)

        vent(søknadId).expectStatus().isForbidden

        verifyIngenEndring()
    }

    @Test
    fun `journalpost med kun aktørId slås opp i PDL og tilgang sjekkes mot fnr`() {
        coEvery { journalpostService.hentJournalpostInfo(journalpostId) } returns info(aktørId = aktørId)
        coEvery { pdlService.identifikatorMedAktørId(aktørId) } returns pdlResponse(fnr)

        vent().expectStatus().isOk

        coVerify(exactly = 1) { pepClient.harSendeInnTilgang(fnr, any()) }
        coVerify(exactly = 1) { aksjonspunktService.settPåVentOgSendTilLos(journalpostId, null) }
    }

    @Test
    fun `journalpost med kun aktørId nektes når saksbehandler mangler tilgang til fnr`() {
        coEvery { journalpostService.hentJournalpostInfo(journalpostId) } returns info(aktørId = aktørId)
        coEvery { pdlService.identifikatorMedAktørId(aktørId) } returns pdlResponse(fnr)
        coEvery { pepClient.harSendeInnTilgang(fnr, any()) } returns false

        vent().expectStatus().isForbidden

        verifyIngenEndring()
    }

    @Test
    fun `journalpost uten identifisert bruker nektes (fail closed)`() {
        coEvery { journalpostService.hentJournalpostInfo(journalpostId) } returns info()

        vent().expectStatus().isForbidden

        verifyIngenEndring()
        coVerify(exactly = 0) { pepClient.harSendeInnTilgang(any<String>(), any()) }
    }

    @Test
    fun `aktørId som ikke kan slås opp i PDL nektes (fail closed)`() {
        coEvery { journalpostService.hentJournalpostInfo(journalpostId) } returns info(aktørId = aktørId)
        coEvery { pdlService.identifikatorMedAktørId(aktørId) } returns null

        vent().expectStatus().isForbidden

        verifyIngenEndring()
    }

    private fun info(norskIdent: String? = null, aktørId: String? = null) = JournalpostInfo(
        journalpostId = journalpostId,
        norskIdent = norskIdent,
        aktørId = aktørId,
        dokumenter = emptyList(),
        mottattDato = LocalDateTime.now(),
        erInngående = true,
        journalpostStatus = "MOTTATT",
        journalpostType = "I"
    )

    private fun søknad(
        søkerId: String = "person-1",
        journalposter: List<String>?,
        barnId: String? = null,
        søknadInnhold: MutableMap<String, Any?>? = null
    ) = SøknadEntitet(
        søknadId = søknadId,
        bunkeId = "bunke",
        søkerId = søkerId,
        barnId = barnId,
        søknad = søknadInnhold,
        journalposter = journalposter?.let { mutableMapOf("journalposter" to it) }
    )

    private fun søknadMedBarn(barnIdent: String): MutableMap<String, Any?> = mutableMapOf(
        "soeknadId" to søknadId,
        "harInfoSomIkkeKanPunsjes" to false,
        "harMedisinskeOpplysninger" to false,
        "barn" to mapOf("norskIdent" to barnIdent)
    )

    private fun pdlResponse(ident: String) = PdlResponse(
        ikkeTilgang = false,
        identPdl = IdentPdl(
            data = IdentPdl.Data(
                IdentPdl.Data.HentIdenter(listOf(IdentPdl.Data.HentIdenter.Identer("FOLKEREGISTERIDENT", false, ident)))
            ),
            errors = null
        )
    )
}

private fun punsjJournalpost() = PunsjJournalpost(
    uuid = UUID.randomUUID(),
    journalpostId = "1234",
    aktørId = null
)
