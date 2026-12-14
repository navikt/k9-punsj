package no.nav.k9punsj.tilgangskontroll

import com.fasterxml.jackson.module.kotlin.convertValue
import com.ninjasquad.springmockk.MockkBean
import io.mockk.Called
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.runBlocking
import no.nav.k9punsj.AbstractContainerBaseTest
import no.nav.k9punsj.domenetjenester.MappeService
import no.nav.k9punsj.domenetjenester.repository.SøknadRepository
import no.nav.k9punsj.felles.dto.OpprettNySøknad
import no.nav.k9punsj.felles.dto.SendSøknad
import no.nav.k9punsj.integrasjoner.k9sak.K9SakService
import no.nav.k9punsj.omsorgspengeraleneomsorg.OmsorgspengerAleneOmsorgRoutes
import no.nav.k9punsj.omsorgspengerkronisksyktbarn.OmsorgspengerKroniskSyktBarnRoutes
import no.nav.k9punsj.omsorgspengermidlertidigalene.NyOmsMASøknad
import no.nav.k9punsj.omsorgspengermidlertidigalene.OmsorgspengerMidlertidigAleneRoutes
import no.nav.k9punsj.omsorgspengermidlertidigalene.OmsorgspengerMidlertidigAleneSøknadDto
import no.nav.k9punsj.omsorgspengerutbetaling.OmsorgspengerutbetalingRoutes
import no.nav.k9punsj.opplaeringspenger.OpplaeringspengerRoutes
import no.nav.k9punsj.opplaeringspenger.OpplaeringspengerSøknadDto
import no.nav.k9punsj.pleiepengerlivetssluttfase.PleiepengerLivetsSluttfaseRoutes
import no.nav.k9punsj.tilgangskontroll.abac.IPepClient
import no.nav.k9punsj.util.LesFraFilUtil
import no.nav.k9punsj.utils.objectMapper
import no.nav.k9punsj.wiremock.JournalpostIds
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.jdbc.JdbcTestUtils
import org.springframework.web.reactive.function.BodyInserters

internal class RelatertePersonerAndreFamilierTest : AbstractContainerBaseTest() {

    @MockkBean
    private lateinit var pepClient: IPepClient

    @MockkBean
    private lateinit var k9SakService: K9SakService

    @Autowired
    private lateinit var mappeService: MappeService

    @Autowired
    private lateinit var soknadRepository: SøknadRepository

    private val mapper = objectMapper()
    private val søker = "02030050163"
    private val barn = "22222222222"
    private val barn2 = "33333333333"
    private val annenForelder = "44444444444"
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
        coEvery { k9SakService.hentPerioderSomFinnesIK9ForSaksnummer(any()) } returns emptyList()
    }

    @AfterEach
    fun rydd() {
        cleanUpDB()
    }

    @Test
    fun `Beskyttet relatert person nektes på les, oppdater, valider og send i alle familier med relaterte personer`(): Unit =
        runBlocking {
            familier().forEach { familie ->
                familie.nektede.forEach { nektetPerson ->
                    cleanUpDB()
                    nektet.clear()
                    clearMocks(pepClient, answers = false)
                    val søknadId = familie.opprett()
                    val utkast = utkast(familie, søknadId)
                    put(familie.oppdaterPath, utkast).expectStatus().isOk
                    val før = soknadRepository.hentSøknad(søknadId)!!
                    nektet += nektetPerson
                    val beskrivelse = "${familie.navn}/$nektetPerson"

                    webTestClient.get().uri("/api${familie.lesPath.substringBefore("/{")}/$søknadId")
                        .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader).exchange().expectStatus().isForbidden
                    put(familie.oppdaterPath, utkast).expectStatus().isForbidden
                    post(familie.validerPath, utkast).expectStatus().isForbidden
                    post(familie.sendPath, SendSøknad(søker, søknadId)).expectStatus().isForbidden

                    val etter = soknadRepository.hentSøknad(søknadId)!!
                    assertThat(etter.søknad).describedAs(beskrivelse).isEqualTo(før.søknad)
                    assertThat(etter.journalposter).describedAs(beskrivelse).isEqualTo(før.journalposter)
                    assertThat(etter.sendtInn).describedAs(beskrivelse).isFalse
                    coVerify { k9SakService wasNot Called }
                    val identer = listOf(søker) + familie.relaterte
                    coVerify(exactly = 1) { pepClient.harLesetilgang(identer, identer, familie.lesPath) }
                    coVerify(exactly = 1) { pepClient.harSendeInnTilgang(identer, identer, familie.sendPepUrl) }
                }
            }
        }

    @Test
    fun `Tillatt søker og relaterte personer gir lesing og sjekker alle personer i alle familier`(): Unit =
        runBlocking {
            familier().forEach { familie ->
                cleanUpDB()
                val søknadId = familie.opprett()
                put(familie.oppdaterPath, utkast(familie, søknadId)).expectStatus().isOk

                webTestClient.get().uri("/api${familie.lesPath.substringBefore("/{")}/$søknadId")
                    .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader).exchange().expectStatus().isOk

                val identer = listOf(søker) + familie.relaterte
                coVerify(exactly = 1) { pepClient.harLesetilgang(identer, identer, familie.lesPath) }
            }
        }

    @Test
    fun `Opprettelse nektes når relatert person er beskyttet og lagrer ingenting`(): Unit = runBlocking {
        val journalpostId = JournalpostIds.FerdigstiltMedSaksnummer
        val oppretting = listOf(
            Triple(OpplaeringspengerRoutes.Urls.NySøknad, nySøknadBody(journalpostId, barn), barn),
            Triple(PleiepengerLivetsSluttfaseRoutes.Urls.NySøknad, nySøknadBody(journalpostId, barn), barn),
            Triple(OmsorgspengerKroniskSyktBarnRoutes.Urls.NySøknad, nySøknadBody(journalpostId, barn), barn),
            Triple(OmsorgspengerAleneOmsorgRoutes.Urls.NySøknad, nySøknadBody(journalpostId, barn), barn),
            Triple(
                OmsorgspengerMidlertidigAleneRoutes.Urls.NySøknad,
                maBody(journalpostId, listOf(barn, barn2), null),
                barn2
            ),
            Triple(
                OmsorgspengerMidlertidigAleneRoutes.Urls.NySøknad,
                maBody(journalpostId, listOf(barn), annenForelder),
                annenForelder
            )
        )

        oppretting.forEach { (url, body, nektetPerson) ->
            nektet.clear()
            nektet += nektetPerson
            post(url, body).expectStatus().isForbidden
                .expectBody(String::class.java)
                .consumeWith { assertThat(it.responseBody).doesNotContain(barn, barn2, annenForelder, søker) }
        }

        assertThat(JdbcTestUtils.countRowsInTable(jdbcTemplate, SøknadRepository.SØKNAD_TABLE)).isZero
        coVerify { k9SakService wasNot Called }
    }

    @Test
    fun `Opprettelse med tillatte relaterte personer lykkes og sjekker alle personene`(): Unit = runBlocking {
        post(
            OmsorgspengerMidlertidigAleneRoutes.Urls.NySøknad,
            maBody(JournalpostIds.FerdigstiltMedSaksnummer, listOf(barn, barn2), annenForelder)
        ).expectStatus().isCreated

        val identer = listOf(søker, barn, barn2, annenForelder)
        coVerify(exactly = 1) {
            pepClient.harSendeInnTilgang(identer, identer, OmsorgspengerMidlertidigAleneRoutes.Urls.NySøknad)
        }
    }

    @Test
    fun `Omsorgspenger utbetaling nekter beskyttet barn i utkastet og korrigering av inntektsmelding har ingen relaterte personer`(): Unit =
        runBlocking {
            val journalpostId = JournalpostIds.FerdigstiltMedSaksnummer
            val omsUt = mappeService.førsteInnsendingOmsorgspengerutbetaling(
                OpprettNySøknad(søker, journalpostId, "ABC123", barn)
            ).søknadId
            put(
                OmsorgspengerutbetalingRoutes.Urls.OppdaterEksisterendeSøknad,
                LesFraFilUtil.søknadFraFrontendOmsUt().apply {
                    put("soekerId", søker)
                    put("journalposter", listOf(journalpostId))
                    put("soeknadId", omsUt)
                }
            ).expectStatus().isOk
            nektet += barn

            webTestClient.get()
                .uri("/api${OmsorgspengerutbetalingRoutes.Urls.HenteSøknad.substringBefore("/{")}/$omsUt")
                .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader).exchange().expectStatus().isForbidden

            val identer = listOf(søker, barn)
            coVerify(exactly = 1) {
                pepClient.harLesetilgang(identer, identer, OmsorgspengerutbetalingRoutes.Urls.HenteSøknad)
            }
        }

    private fun nySøknadBody(journalpostId: String, pleietrengende: String) = mapOf(
        "norskIdent" to søker,
        "journalpostId" to journalpostId,
        "k9saksnummer" to "ABC123",
        "pleietrengendeIdent" to pleietrengende
    )

    private fun maBody(journalpostId: String, barn: List<String>, annenPart: String?) = NyOmsMASøknad(
        norskIdent = søker,
        journalpostId = journalpostId,
        annenPart = annenPart,
        barn = barn.map { OmsorgspengerMidlertidigAleneSøknadDto.BarnDto(it, null) },
        k9saksnummer = "ABC123"
    )

    private fun utkast(familie: Familie, søknadId: String): MutableMap<String, Any?> =
        familie.fixture().apply {
            put("soekerId", søker)
            put("journalposter", listOf(JournalpostIds.FerdigstiltMedSaksnummer))
            put("soeknadId", søknadId)
        }

    private fun put(path: String, body: Any) = webTestClient.put()
        .uri("/api$path")
        .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(body)
        .exchange()

    private fun post(path: String, body: Any) = webTestClient.post()
        .uri("/api$path")
        .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
        .contentType(MediaType.APPLICATION_JSON)
        .body(BodyInserters.fromValue(body))
        .exchange()

    private fun olpFixture(): MutableMap<String, Any?> {
        val fixture = mapper.convertValue<OpplaeringspengerSøknadDto>(LesFraFilUtil.søknadFraFrontendOlpFull())
        val periode = requireNotNull(fixture.soeknadsperiode).first()
        return mapper.convertValue(
            fixture.copy(
                kurs = requireNotNull(fixture.kurs).copy(
                    kursperioder = listOf(OpplaeringspengerSøknadDto.KursPeriode(periode = periode))
                )
            )
        )
    }

    private fun familier(): List<Familie> {
        val journalpostId = JournalpostIds.FerdigstiltMedSaksnummer
        val nySøknad = OpprettNySøknad(søker, journalpostId, "ABC123", "17420373147")
        return listOf(
            Familie(
                "OLP",
                OpplaeringspengerRoutes.Urls.HenteSøknad,
                OpplaeringspengerRoutes.Urls.OppdaterEksisterendeSøknad,
                OpplaeringspengerRoutes.Urls.ValiderSøknad,
                OpplaeringspengerRoutes.Urls.SendEksisterendeSøknad,
                { olpFixture() },
                { mappeService.førsteInnsendingOlp(nySøknad).søknadId },
                listOf(barn),
                listOf(barn)
            ),
            Familie(
                "PLS",
                PleiepengerLivetsSluttfaseRoutes.Urls.HenteSøknad,
                PleiepengerLivetsSluttfaseRoutes.Urls.OppdaterEksisterendeSøknad,
                PleiepengerLivetsSluttfaseRoutes.Urls.ValiderSøknad,
                PleiepengerLivetsSluttfaseRoutes.Urls.SendEksisterendeSøknad,
                { LesFraFilUtil.søknadFraFrontendPls() },
                { mappeService.forsteInnsendingPls(nySøknad).søknadId },
                listOf(barn),
                listOf(barn)
            ),
            Familie(
                "KSB",
                OmsorgspengerKroniskSyktBarnRoutes.Urls.HenteSøknad,
                OmsorgspengerKroniskSyktBarnRoutes.Urls.OppdaterEksisterendeSøknad,
                OmsorgspengerKroniskSyktBarnRoutes.Urls.ValiderSøknad,
                OmsorgspengerKroniskSyktBarnRoutes.Urls.SendEksisterendeSøknad,
                { LesFraFilUtil.søknadFraFrontendOmsKSB() },
                { mappeService.førsteInnsendingOmsKSB(nySøknad).søknadId },
                listOf(barn),
                listOf(barn)
            ),
            Familie(
                "AO",
                OmsorgspengerAleneOmsorgRoutes.Urls.HenteSøknad,
                OmsorgspengerAleneOmsorgRoutes.Urls.OppdaterEksisterendeSøknad,
                OmsorgspengerAleneOmsorgRoutes.Urls.ValiderSøknad,
                OmsorgspengerAleneOmsorgRoutes.Urls.SendEksisterendeSøknad,
                { LesFraFilUtil.søknadFraFrontendOmsAO() },
                { mappeService.førsteInnsendingOmsAO(nySøknad).søknadId },
                listOf(barn),
                listOf(barn)
            ),
            Familie(
                "MA",
                OmsorgspengerMidlertidigAleneRoutes.Urls.HenteSøknad,
                OmsorgspengerMidlertidigAleneRoutes.Urls.OppdaterEksisterendeSøknad,
                OmsorgspengerMidlertidigAleneRoutes.Urls.ValiderSøknad,
                OmsorgspengerMidlertidigAleneRoutes.Urls.SendEksisterendeSøknad,
                { LesFraFilUtil.søknadFraFrontendOmsMA() },
                {
                    mappeService.førsteInnsendingOmsMA(
                        NyOmsMASøknad(
                            søker,
                            journalpostId,
                            null,
                            listOf(OmsorgspengerMidlertidigAleneSøknadDto.BarnDto(barn, null)),
                            "ABC123"
                        )
                    ).søknadId
                },
                listOf(barn, barn2, annenForelder),
                listOf(barn, barn2, annenForelder)
            ),
            Familie(
                "OmsUt",
                OmsorgspengerutbetalingRoutes.Urls.HenteSøknad,
                OmsorgspengerutbetalingRoutes.Urls.OppdaterEksisterendeSøknad,
                OmsorgspengerutbetalingRoutes.Urls.ValiderSøknad,
                OmsorgspengerutbetalingRoutes.Urls.SendEksisterendeSøknad,
                { LesFraFilUtil.søknadFraFrontendOmsUt() },
                { mappeService.førsteInnsendingOmsorgspengerutbetaling(nySøknad).søknadId },
                listOf(barn),
                listOf(barn),
                "/api${OmsorgspengerutbetalingRoutes.Urls.SendEksisterendeSøknad}"
            )
        )
    }

    private data class Familie(
        val navn: String,
        val lesPath: String,
        val oppdaterPath: String,
        val validerPath: String,
        val sendPath: String,
        val fixture: () -> MutableMap<String, Any?>,
        val opprett: suspend () -> String,
        val relaterte: List<String>,
        val nektede: List<String>,
        val sendPepUrl: String = sendPath
    )
}
