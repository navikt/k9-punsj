package no.nav.k9punsj.pleiepengersyktbarn

import com.ninjasquad.springmockk.MockkBean
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.runBlocking
import no.nav.k9punsj.AbstractContainerBaseTest
import no.nav.k9punsj.domenetjenester.repository.SøknadRepository
import no.nav.k9punsj.felles.dto.OpprettNySøknad
import no.nav.k9punsj.integrasjoner.k9sak.K9SakService
import no.nav.k9punsj.journalpost.JournalpostRepository
import no.nav.k9punsj.tilgangskontroll.abac.IPepClient
import no.nav.k9punsj.util.LesFraFilUtil
import no.nav.k9punsj.util.SøknadJson
import no.nav.k9punsj.wiremock.JournalpostIds
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import java.util.UUID

internal class PleiepengerSyktBarnAuthorizationTest : AbstractContainerBaseTest() {

    @MockkBean
    private lateinit var pepClient: IPepClient

    @MockkBean
    private lateinit var k9SakService: K9SakService

    @Autowired
    private lateinit var soknadRepository: SøknadRepository

    @Autowired
    private lateinit var journalpostRepository: JournalpostRepository

    private val søknadTypeUri = "pleiepenger-sykt-barn-soknad"
    private val norskIdent = "02030050163"
    private val identerMedBarn = listOf(norskIdent, "22222222222")

    @BeforeEach
    fun configureAuthorization() {
        coEvery { pepClient.harLesetilgang(any(), any()) } returns true
        coEvery { pepClient.harSendeInnTilgang(any(), any()) } returns true
        coEvery { pepClient.harLesetilgang(any<List<String>>(), any(), any()) } returns true
        coEvery { pepClient.harSendeInnTilgang(any<List<String>>(), any(), any()) } returns true
        coEvery { k9SakService.hentPerioderSomFinnesIK9ForSaksnummer(any()) } returns emptyList()
    }

    @AfterEach
    fun teardown() {
        cleanUpDB()
    }

    @Test
    fun `Avviser lesing uten tilgang uten å returnere søknaden`(): Unit = runBlocking {
        val søknadId = opprettUtkast()
        coEvery {
            pepClient.harLesetilgang(norskIdent, PleiepengerSyktBarnRoutes.Urls.HenteSøknad)
        } returns false

        webTestClient.get()
            .uri("/api/$søknadTypeUri/mappe/$søknadId")
            .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
            .exchange()
            .expectStatus().isForbidden
            .expectBody(String::class.java)
            .consumeWith {
                assertThat(it.responseBody)
                    .doesNotContain(norskIdent, søknadId)
            }

        coVerify(exactly = 1) {
            pepClient.harLesetilgang(norskIdent, PleiepengerSyktBarnRoutes.Urls.HenteSøknad)
        }
    }

    @Test
    fun `Lesing av eldre søknad fyller søkeridentitet fra persistert søker`(): Unit = runBlocking {
        val søknadId = opprettUtkast()
        val lagretSøknad = soknadRepository.hentSøknad(søknadId)!!
        soknadRepository.oppdaterSøknad(
            lagretSøknad.copy(
                søknad = lagretSøknad.søknad!!.toMutableMap().apply { put("soekerId", null) }
            )
        )

        val body = webTestClient.get()
            .uri("/api/$søknadTypeUri/mappe/$søknadId")
            .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
            .exchange()
            .expectStatus().isOk
            .expectBody(PleiepengerSyktBarnSøknadDto::class.java)
            .returnResult()
            .responseBody!!

        assertThat(body.soeknadId).isEqualTo(søknadId)
        assertThat(body.soekerId).isEqualTo(norskIdent)
        coVerify(exactly = 1) {
            pepClient.harLesetilgang(norskIdent, PleiepengerSyktBarnRoutes.Urls.HenteSøknad)
        }
    }

    @Test
    fun `Bevarer feilrespons for oppdatering av søknad som ikke finnes`(): Unit = runBlocking {
        val søknad = LesFraFilUtil.søknadFraFrontend().apply {
            put("soekerId", norskIdent)
            put("soeknadId", UUID.randomUUID().toString())
        }

        oppdaterSøknad(søknad)
            .expectStatus().is5xxServerError

        coVerify(exactly = 0) { pepClient.harSendeInnTilgang(any(), any()) }
    }

    @Test
    fun `Avviser oppdatering basert på lagret søker og unngår sideeffekter`(): Unit = runBlocking {
        val førsteJournalpost = "psb-authorization-initial"
        val nyJournalpost = "psb-authorization-denied-update"
        val søknadId = opprettUtkast(førsteJournalpost)
        val lagretFør = soknadRepository.hentSøknad(søknadId)!!
        coEvery {
            pepClient.harSendeInnTilgang(identerMedBarn, identerMedBarn, PleiepengerSyktBarnRoutes.Urls.OppdaterEksisterendeSøknad)
        } returns false
        val søknad = LesFraFilUtil.søknadFraFrontend().apply {
            put("soekerId", "02020050134")
            put("soeknadId", søknadId)
            put("journalposter", arrayOf(nyJournalpost))
        }

        oppdaterSøknad(søknad)
            .expectStatus().isForbidden
            .expectBody(String::class.java)
            .consumeWith {
                assertThat(it.responseBody)
                    .doesNotContain(norskIdent, søknadId, nyJournalpost)
            }

        val lagretEtter = soknadRepository.hentSøknad(søknadId)!!
        assertThat(lagretEtter.søknad).isEqualTo(lagretFør.søknad)
        assertThat(lagretEtter.journalposter).isEqualTo(lagretFør.journalposter)
        assertThat(journalpostRepository.hentHvis(nyJournalpost)).isNull()
        coVerify(exactly = 1) {
            pepClient.harSendeInnTilgang(identerMedBarn, identerMedBarn, PleiepengerSyktBarnRoutes.Urls.OppdaterEksisterendeSøknad)
        }
    }

    @Test
    fun `Avviser validering basert på lagret søker før valideringsarbeid og lagring`(): Unit = runBlocking {
        val førsteJournalpost = "psb-authorization-validation-initial"
        val søknadId = opprettUtkast(førsteJournalpost)
        val lagretFør = soknadRepository.hentSøknad(søknadId)!!
        coEvery {
            pepClient.harSendeInnTilgang(identerMedBarn, identerMedBarn, PleiepengerSyktBarnRoutes.Urls.ValiderSøknad)
        } returns false
        val søknad = valideringssøknad(søknadId, "02020050134")

        validerSøknad(søknad)
            .expectStatus().isForbidden
            .expectBody(String::class.java)
            .consumeWith {
                assertThat(it.responseBody)
                    .doesNotContain(norskIdent, søknadId, førsteJournalpost)
            }

        val lagretEtter = soknadRepository.hentSøknad(søknadId)!!
        assertThat(lagretEtter.søknad).isEqualTo(lagretFør.søknad)
        assertThat(lagretEtter.journalposter).isEqualTo(lagretFør.journalposter)
        coVerify(exactly = 0) {
            k9SakService.hentPerioderSomFinnesIK9ForSaksnummer(any())
        }
        coVerify(exactly = 1) {
            pepClient.harSendeInnTilgang(identerMedBarn, identerMedBarn, PleiepengerSyktBarnRoutes.Urls.ValiderSøknad)
        }
    }

    @Test
    fun `Godkjent validering lagrer utkastet og bevart oppførsel for innsendt søknad`(): Unit = runBlocking {
        val søknadId = opprettUtkast(JournalpostIds.FerdigstiltMedSaksnummer)
        val søknad = valideringssøknad(søknadId, norskIdent)

        validerSøknad(søknad).expectStatus().isAccepted
        assertThat(soknadRepository.hentSøknad(søknadId)!!.søknad).isNotNull

        soknadRepository.markerSomSendtInn(søknadId)
        val sendtInnFør = soknadRepository.hentSøknad(søknadId)!!

        oppdaterSøknad(søknad)
            .expectStatus().isBadRequest

        validerSøknad(søknad).expectStatus().isAccepted
        val sendtInnEtter = soknadRepository.hentSøknad(søknadId)!!
        assertThat(sendtInnEtter.sendtInn).isTrue()
        assertThat(sendtInnEtter.søknad).isEqualTo(sendtInnFør.søknad)
        assertThat(sendtInnEtter.journalposter).isEqualTo(sendtInnFør.journalposter)
    }

    @Test
    fun `Oppdatering og validering bruker lagret søker ved mapping og lagring`(): Unit = runBlocking {
        val søknadId = opprettUtkast(JournalpostIds.FerdigstiltMedSaksnummer)
        val søknad = valideringssøknad(søknadId, "02020050134")

        oppdaterSøknad(søknad)
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.soekerId").isEqualTo(norskIdent)

        coVerify(exactly = 1) {
            pepClient.harSendeInnTilgang(identerMedBarn, identerMedBarn, PleiepengerSyktBarnRoutes.Urls.OppdaterEksisterendeSøknad)
        }
        assertThat(soknadRepository.hentSøknad(søknadId)!!.søknad!!["soekerId"]).isEqualTo(norskIdent)

        validerSøknad(søknad)
            .expectStatus().isAccepted
        coVerify(exactly = 1) {
            pepClient.harSendeInnTilgang(identerMedBarn, identerMedBarn, PleiepengerSyktBarnRoutes.Urls.ValiderSøknad)
        }
        assertThat(soknadRepository.hentSøknad(søknadId)!!.søknad!!["soekerId"]).isEqualTo(norskIdent)
    }

    @Test
    fun `PSB betinget lagring nekter gammel journalpost-snapshot og innsendt søknad`(): Unit = runBlocking {
        val søknadId = opprettUtkast(JournalpostIds.FerdigstiltMedSaksnummer)
        val snapshot = soknadRepository.hentSøknad(søknadId)!!
        val nyereJournalposter = snapshot.copy(
            søknad = snapshot.søknad!!.toMutableMap().apply { put("samtidigEndring", "ny") },
            journalposter = mutableMapOf(
                "journalposter" to listOf(JournalpostIds.FerdigstiltMedSaksnummer, "approved-synthetic-new-journalpost")
            )
        )
        soknadRepository.oppdaterSøknad(nyereJournalposter)

        val staleUpdate = snapshot.copy(
            søknad = snapshot.søknad!!.toMutableMap().apply { put("samtidigEndring", "gammel") },
            journalposter = mutableMapOf(
                "journalposter" to listOf(JournalpostIds.FerdigstiltMedSaksnummer, "approved-synthetic-stale-journalpost")
            )
        )
        assertThat(soknadRepository.oppdaterUtkast(snapshot, staleUpdate)).isFalse()

        val etterStaleForsøk = soknadRepository.hentSøknad(søknadId)!!
        assertThat(etterStaleForsøk.søknad).isEqualTo(nyereJournalposter.søknad)
        assertThat(etterStaleForsøk.journalposter).isEqualTo(nyereJournalposter.journalposter)

        val submittedSnapshot = etterStaleForsøk
        soknadRepository.markerSomSendtInn(søknadId)
        val submittedUpdate = submittedSnapshot.copy(
            søknad = submittedSnapshot.søknad!!.toMutableMap().apply { put("etterInnsending", true) }
        )
        assertThat(soknadRepository.oppdaterUtkast(submittedSnapshot, submittedUpdate)).isFalse()

        val etterInnsendingsForsøk = soknadRepository.hentSøknad(søknadId)!!
        assertThat(etterInnsendingsForsøk.sendtInn).isTrue()
        assertThat(etterInnsendingsForsøk.søknad).isEqualTo(submittedSnapshot.søknad)
        assertThat(etterInnsendingsForsøk.journalposter).isEqualTo(submittedSnapshot.journalposter)
    }

    private fun opprettUtkast(journalpostId: String = "psb-authorization-seed"): String {
        val location = webTestClient.post()
            .uri("/api/$søknadTypeUri")
            .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
            .bodyValue(
                OpprettNySøknad(
                    norskIdent = norskIdent,
                    journalpostId = journalpostId,
                    k9saksnummer = "ABC123",
                    pleietrengendeIdent = null,
                    annenPart = null
                )
            )
            .exchange()
            .expectStatus().isCreated
            .expectHeader().exists("Location")
            .expectBody()
            .returnResult()
            .responseHeaders.location!!

        return location.path.substringAfterLast("/")
    }

    private fun valideringssøknad(søknadId: String, søker: String): SøknadJson =
        LesFraFilUtil.søknadFraFrontend().apply {
            put("soekerId", søker)
            put("soeknadId", søknadId)
            put("journalposter", arrayOf(JournalpostIds.FerdigstiltMedSaksnummer))
        }

    private fun oppdaterSøknad(søknad: SøknadJson) = webTestClient.put()
        .uri("/api/$søknadTypeUri/oppdater")
        .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
        .bodyValue(søknad)
        .exchange()

    private fun validerSøknad(søknad: SøknadJson) = webTestClient.post()
        .uri("/api/$søknadTypeUri/valider")
        .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
        .bodyValue(søknad)
        .exchange()
}
