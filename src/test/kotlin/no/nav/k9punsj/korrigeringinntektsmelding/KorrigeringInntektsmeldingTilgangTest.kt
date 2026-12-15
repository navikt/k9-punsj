package no.nav.k9punsj.korrigeringinntektsmelding

import com.ninjasquad.springmockk.MockkBean
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.runBlocking
import no.nav.k9punsj.AbstractContainerBaseTest
import no.nav.k9punsj.domenetjenester.MappeService
import no.nav.k9punsj.domenetjenester.repository.SøknadRepository
import no.nav.k9punsj.felles.dto.OpprettNySøknad
import no.nav.k9punsj.felles.dto.SendSøknad
import no.nav.k9punsj.integrasjoner.k9sak.K9SakService
import no.nav.k9punsj.omsorgspengerutbetaling.OmsorgspengerutbetalingRoutes
import no.nav.k9punsj.tilgangskontroll.abac.IPepClient
import no.nav.k9punsj.util.LesFraFilUtil
import no.nav.k9punsj.wiremock.JournalpostIds
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType

internal class KorrigeringInntektsmeldingTilgangTest : AbstractContainerBaseTest() {

    @MockkBean
    private lateinit var pepClient: IPepClient

    @MockkBean
    private lateinit var k9SakService: K9SakService

    @Autowired
    private lateinit var mappeService: MappeService

    @Autowired
    private lateinit var soknadRepository: SøknadRepository

    private val søker = "02030050163"
    private val barn = "22222222222"
    private val nektet = mutableSetOf<String>()

    @BeforeEach
    fun gjørKlar() {
        nektet.clear()
        coEvery { pepClient.harLesetilgang(any<String>(), any()) } answers { firstArg<String>() !in nektet }
        coEvery { pepClient.harSendeInnTilgang(any<String>(), any()) } answers { firstArg<String>() !in nektet }
        coEvery { pepClient.harLesetilgang(any<List<String>>(), any(), any()) } answers {
            firstArg<List<String>>().none { it in nektet }
        }
        coEvery { pepClient.harSendeInnTilgang(any<List<String>>(), any(), any()) } answers {
            firstArg<List<String>>().none { it in nektet }
        }
    }

    @AfterEach
    fun rydd() {
        cleanUpDB()
    }

    private suspend fun beskyttetOmsUtUtkast(): String {
        val id = mappeService.førsteInnsendingOmsorgspengerutbetaling(
            OpprettNySøknad(søker, JournalpostIds.FerdigstiltMedSaksnummer, "ABC123", barn)
        ).søknadId
        val utkast = LesFraFilUtil.søknadFraFrontendOmsUt().apply {
            put("soekerId", søker)
            put("journalposter", listOf(JournalpostIds.FerdigstiltMedSaksnummer))
            put("soeknadId", id)
        }
        webTestClient.put().uri("/api${OmsorgspengerutbetalingRoutes.Urls.OppdaterEksisterendeSøknad}")
            .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
            .contentType(MediaType.APPLICATION_JSON).bodyValue(utkast).exchange().expectStatus().isOk
        return id
    }

    private suspend fun korrigering(): String =
        mappeService.førsteInnsendingKorrigeringIm(
            OpprettNySøknad(søker, JournalpostIds.FerdigstiltMedSaksnummer, "ABC123", null)
        ).søknadId

    private fun korrigeringDto(id: String) = KorrigeringInntektsmeldingDto(
        soeknadId = id,
        soekerId = søker,
        journalposter = listOf(JournalpostIds.FerdigstiltMedSaksnummer),
        organisasjonsnummer = "999999999"
    )

    private fun les(id: String) = webTestClient.get()
        .uri("/api${KorrigeringInntektsmeldingRoutes.Urls.HenteMappe}/$id")
        .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
        .exchange()

    @Test
    fun `Direkte lesing av beskyttet OmsUt-utkast nektes via begge ruter`(): Unit = runBlocking {
        val beskyttet = beskyttetOmsUtUtkast()
        val korrigering = korrigering()
        nektet += barn

        les(beskyttet).expectStatus().isForbidden
            .expectBody(String::class.java).consumeWith { assertThat(it.responseBody).doesNotContain(barn) }
        webTestClient.get().uri("/api${OmsorgspengerutbetalingRoutes.Urls.HenteMappe}/$beskyttet")
            .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader).exchange().expectStatus().isForbidden
        les(korrigering).expectStatus().isOk
        val personer = listOf(søker, barn)
        coVerify { pepClient.harLesetilgang(personer, personer, KorrigeringInntektsmeldingRoutes.Urls.HenteSøknad) }
    }

    @Test
    fun `Oppdatering, validering og innsending av beskyttet OmsUt-utkast nektes uten endring`(): Unit = runBlocking {
        val beskyttet = beskyttetOmsUtUtkast()
        val før = soknadRepository.hentSøknad(beskyttet)!!
        nektet += barn

        val dto = korrigeringDto(beskyttet)
        webTestClient.put().uri("/api${KorrigeringInntektsmeldingRoutes.Urls.OppdaterEksisterendeSøknad}")
            .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
            .contentType(MediaType.APPLICATION_JSON).bodyValue(dto).exchange().expectStatus().isForbidden
        webTestClient.post().uri("/api${KorrigeringInntektsmeldingRoutes.Urls.ValiderSøknad}")
            .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
            .contentType(MediaType.APPLICATION_JSON).bodyValue(dto).exchange().expectStatus().isForbidden
        webTestClient.post().uri("/api${KorrigeringInntektsmeldingRoutes.Urls.SendEksisterendeSøknad}")
            .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
            .contentType(MediaType.APPLICATION_JSON).bodyValue(SendSøknad(søker, beskyttet)).exchange().expectStatus().isForbidden

        val personer = listOf(søker, barn)
        with(KorrigeringInntektsmeldingRoutes.Urls) {
            listOf(OppdaterEksisterendeSøknad, ValiderSøknad, SendEksisterendeSøknad).forEach { url ->
                coVerify(exactly = 1) { pepClient.harSendeInnTilgang(personer, personer, url) }
            }
        }
        coVerify { k9SakService wasNot Called }
        val etter = soknadRepository.hentSøknad(beskyttet)!!
        assertThat(etter.søknad).isEqualTo(før.søknad)
        assertThat(etter.journalposter).isEqualTo(før.journalposter)
        assertThat(etter.sendtInn).isFalse
    }

    @Test
    fun `Ekte korrigering uten barn oppdateres fortsatt og sjekker bare søker`(): Unit = runBlocking {
        val korrigering = korrigering()

        webTestClient.put().uri("/api${KorrigeringInntektsmeldingRoutes.Urls.OppdaterEksisterendeSøknad}")
            .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(korrigeringDto(korrigering))
            .exchange().expectStatus().isOk
        coVerify { pepClient.harSendeInnTilgang(søker, KorrigeringInntektsmeldingRoutes.Urls.OppdaterEksisterendeSøknad) }
    }
}
