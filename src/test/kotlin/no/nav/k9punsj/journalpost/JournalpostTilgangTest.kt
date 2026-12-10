package no.nav.k9punsj.journalpost

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import no.nav.k9punsj.akjonspunkter.AksjonspunktRepository
import no.nav.k9punsj.akjonspunkter.AksjonspunktService
import no.nav.k9punsj.integrasjoner.dokarkiv.DokarkivGateway
import no.nav.k9punsj.journalpost.dto.PunsjJournalpost
import no.nav.k9punsj.tilgangskontroll.AuthenticationHandler
import no.nav.k9punsj.tilgangskontroll.azuregraph.IAzureGraphService
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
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

    private fun client(driftGruppeId: String? = DRIFT_GRUPPE): WebTestClient {
        val routes = JournalpostDriftRoutes(
            authenticationHandler = passthroughAuthenticationHandler(),
            journalpostService = journalpostService,
            aksjonspunktService = aksjonspunktService,
            aksjonspunktRepository = mockk<AksjonspunktRepository>(),
            dokarkivGateway = mockk<DokarkivGateway>(),
            azureGraphService = azureGraphService,
            driftGruppeId = driftGruppeId,
        )
        return WebTestClient.bindToRouterFunction(routes.JournalpostDriftRoutes()).build()
    }

    @BeforeEach
    fun setUp() {
        coEvery { azureGraphService.hentEnhetForInnloggetBruker() } returns "4403"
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
}


private fun punsjJournalpost() = PunsjJournalpost(
    uuid = UUID.randomUUID(),
    journalpostId = "1234",
    aktørId = null
)
