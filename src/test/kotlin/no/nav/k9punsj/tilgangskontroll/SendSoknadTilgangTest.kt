package no.nav.k9punsj.tilgangskontroll

import com.fasterxml.jackson.module.kotlin.convertValue
import com.ninjasquad.springmockk.MockkBean
import io.mockk.Called
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import kotlinx.coroutines.runBlocking
import no.nav.k9punsj.AbstractContainerBaseTest
import no.nav.k9punsj.domenetjenester.MappeService
import no.nav.k9punsj.domenetjenester.repository.SøknadRepository
import no.nav.k9punsj.felles.dto.OpprettNySøknad
import no.nav.k9punsj.felles.dto.SendSøknad
import no.nav.k9punsj.felles.dto.SøknadEntitet
import no.nav.k9punsj.integrasjoner.k9sak.K9SakService
import no.nav.k9punsj.korrigeringinntektsmelding.KorrigeringInntektsmeldingRoutes
import no.nav.k9punsj.omsorgspengeraleneomsorg.OmsorgspengerAleneOmsorgRoutes
import no.nav.k9punsj.omsorgspengerkronisksyktbarn.OmsorgspengerKroniskSyktBarnRoutes
import no.nav.k9punsj.omsorgspengermidlertidigalene.NyOmsMASøknad
import no.nav.k9punsj.omsorgspengermidlertidigalene.OmsorgspengerMidlertidigAleneRoutes
import no.nav.k9punsj.omsorgspengermidlertidigalene.OmsorgspengerMidlertidigAleneSøknadDto
import no.nav.k9punsj.omsorgspengerutbetaling.OmsorgspengerutbetalingRoutes
import no.nav.k9punsj.opplaeringspenger.OpplaeringspengerRoutes
import no.nav.k9punsj.opplaeringspenger.OpplaeringspengerSøknadDto
import no.nav.k9punsj.pleiepengerlivetssluttfase.PleiepengerLivetsSluttfaseRoutes
import no.nav.k9punsj.pleiepengersyktbarn.PleiepengerSyktBarnRoutes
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
import org.springframework.web.reactive.function.BodyInserters

internal class SendSoknadTilgangTest : AbstractContainerBaseTest() {

    @MockkBean
    private lateinit var pepClient: IPepClient

    @MockkBean
    private lateinit var k9SakService: K9SakService

    @Autowired
    private lateinit var mappeService: MappeService

    @Autowired
    private lateinit var soknadRepository: SøknadRepository

    private val mapper = objectMapper()
    private val lagretSøker = "02030050163"
    private val annenPerson = "01010050023"
    private val pleietrengendeIdent = "17420373147"
    private val fixtureBarn = "22222222222"

    @BeforeEach
    fun gjørKlar() {
        stubSendInnTilgang(true)
        coEvery { k9SakService.hentPerioderSomFinnesIK9ForSaksnummer(any()) } returns emptyList()
    }

    @AfterEach
    fun rydd() {
        cleanUpDB()
    }

    @Test
    fun `Innsending med lagret søker og tilgang gir 202 og sender inn søknaden på alle åtte ruter`(): Unit =
        runBlocking {
            coEvery { k9SakService.opprettSakOgSendInnSøknad(any(), any(), any(), any(), any(), any()) } just Runs
            coEvery { k9SakService.sendInnSoeknad(any(), any(), any(), any(), any()) } just Runs

            sendCases().forEach { gammel ->
                cleanUpDB()
                val case = gammel.copy(søknadId = gammel.opprett())
                fyllUtSøknad(case)
                assertThat(soknadRepository.hentSøknad(case.søknadId)!!.sendtInn).describedAs(case.navn).isFalse

                send(case.sendPath, SendSøknad(lagretSøker, case.søknadId))
                    .expectStatus().isAccepted

                assertThat(soknadRepository.hentSøknad(case.søknadId)!!.sendtInn).describedAs(case.navn).isTrue
                verifiserInnsendingstilgang(case.etterUtfylling, case.sendPath)
            }
        }

    @Test
    fun `Innsending med lagret søker uten tilgang gir 403 uten innsending eller endringer på alle åtte ruter`(): Unit =
        runBlocking {
            stubSendInnTilgang(false)
            val søknader = opprettSøknader()

            søknader.forEach { case ->
                val før = soknadRepository.hentSøknad(case.søknadId)!!

                assertForbudt(case, SendSøknad(lagretSøker, case.søknadId))

                assertUendret(case, før)
                verifiserInnsendingstilgang(case.opprettet, case.sendPath)
            }
            coVerify { k9SakService wasNot Called }
        }

    @Test
    fun `Innsending med annen identitet enn lagret søker gir 403 selv om begge har tilgang på alle åtte ruter`(): Unit =
        runBlocking {
            val søknader = opprettSøknader()

            søknader.forEach { case ->
                val før = soknadRepository.hentSøknad(case.søknadId)!!

                assertForbudt(case, SendSøknad(annenPerson, case.søknadId))

                assertUendret(case, før)
                verifiserInnsendingstilgang(case.opprettet, case.sendPath)
            }
            coVerify(exactly = 0) { pepClient.harSendeInnTilgang(annenPerson, any()) }
            coVerify { k9SakService wasNot Called }
        }

    @Test
    fun `Innsending med annen identitet uten tilgang for lagret søker gir 403 uten endringer på alle åtte ruter`(): Unit =
        runBlocking {
            coEvery { pepClient.harSendeInnTilgang(any<String>(), any()) } answers { firstArg<String>() != lagretSøker }
            coEvery { pepClient.harSendeInnTilgang(any<List<String>>(), any(), any()) } answers {
                lagretSøker !in firstArg<List<String>>()
            }
            val søknader = opprettSøknader()

            søknader.forEach { case ->
                val før = soknadRepository.hentSøknad(case.søknadId)!!

                assertForbudt(case, SendSøknad(annenPerson, case.søknadId))

                assertUendret(case, før)
            }
            coVerify(exactly = 0) { pepClient.harSendeInnTilgang(annenPerson, any()) }
            coVerify { k9SakService wasNot Called }
        }

    @Test
    fun `Utkast med avvikende eller manglende søker i lagret JSON avvises på alle åtte ruter`(): Unit =
        runBlocking {
            sendCases().forEach { mal ->
                cleanUpDB()
                val case = mal.copy(søknadId = mal.opprett())
                fyllUtSøknad(case)
                val utkast = soknadRepository.hentSøknad(case.søknadId)!!
                for (ident in listOf(annenPerson, null)) {
                    val innhold = utkast.søknad!!.toMutableMap()
                    if (ident == null) {
                        innhold.remove("soekerId")
                    } else {
                        innhold["soekerId"] = ident
                    }
                    soknadRepository.oppdaterSøknad(utkast.copy(søknad = innhold))
                    val før = soknadRepository.hentSøknad(case.søknadId)!!

                    assertForbudt(case, SendSøknad(lagretSøker, case.søknadId))

                    assertUendret(case, før)
                }
            }
            coVerify { k9SakService wasNot Called }
        }

    private fun stubSendInnTilgang(tilgang: Boolean) {
        coEvery { pepClient.harSendeInnTilgang(any<String>(), any()) } returns tilgang
        coEvery { pepClient.harSendeInnTilgang(any<List<String>>(), any(), any()) } returns tilgang
    }

    private fun verifiserInnsendingstilgang(relaterte: List<String>, url: String) {
        val identer = listOf(lagretSøker) + relaterte
        if (relaterte.isEmpty()) {
            coVerify(exactly = 1) { pepClient.harSendeInnTilgang(lagretSøker, url) }
        } else {
            coVerify(exactly = 1) { pepClient.harSendeInnTilgang(identer, identer, url) }
        }
    }

    private fun fyllUtSøknad(case: SendCase) {
        val utkast = case.fixture().apply {
            put("soekerId", lagretSøker)
            put("journalposter", listOf(JournalpostIds.FerdigstiltMedSaksnummer))
            put("soeknadId", case.søknadId)
        }
        webTestClient.put()
            .uri("/api${case.oppdaterPath}")
            .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
            .bodyValue(utkast)
            .exchange()
            .expectStatus().isOk
    }

    private fun send(path: String, sendSøknad: SendSøknad) = webTestClient.post()
        .uri("/api$path")
        .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
        .body(BodyInserters.fromValue(sendSøknad))
        .exchange()

    private fun assertForbudt(case: SendCase, sendSøknad: SendSøknad) {
        send(case.sendPath, sendSøknad)
            .expectStatus().isForbidden
            .expectBody(String::class.java)
            .consumeWith {
                assertThat(it.responseBody)
                    .describedAs(case.navn)
                    .isEqualTo("Du har ikke lov til og sende på denne personen")
                    .doesNotContain(lagretSøker, annenPerson, case.søknadId)
            }
    }

    private suspend fun assertUendret(case: SendCase, før: SøknadEntitet) {
        val etter = soknadRepository.hentSøknad(case.søknadId)!!
        assertThat(etter.søknad).describedAs(case.navn).isEqualTo(før.søknad)
        assertThat(etter.journalposter).describedAs(case.navn).isEqualTo(før.journalposter)
        assertThat(etter.endret_av).describedAs(case.navn).isEqualTo(før.endret_av)
        assertThat(etter.sendtInn).describedAs(case.navn).isFalse
    }

    private suspend fun opprettSøknader(): List<SendCase> = sendCases().map { it.copy(søknadId = it.opprett()) }

    private fun sendCases(): List<SendCase> {
        val journalpostId = JournalpostIds.FerdigstiltMedSaksnummer
        val nySøknad = OpprettNySøknad(
            norskIdent = lagretSøker,
            journalpostId = journalpostId,
            k9saksnummer = "ABC123",
            pleietrengendeIdent = pleietrengendeIdent
        )
        val midlertidigAlene = NyOmsMASøknad(
            norskIdent = lagretSøker,
            journalpostId = journalpostId,
            barn = listOf(OmsorgspengerMidlertidigAleneSøknadDto.BarnDto(pleietrengendeIdent, null)),
            k9saksnummer = "ABC123"
        )

        return listOf(
            SendCase(
                "PSB",
                PleiepengerSyktBarnRoutes.Urls.SendEksisterendeSøknad,
                PleiepengerSyktBarnRoutes.Urls.OppdaterEksisterendeSøknad,
                { LesFraFilUtil.søknadFraFrontend() },
                { mappeService.førsteInnsendingPsb(nySøknad).søknadId },
                listOf(pleietrengendeIdent),
                listOf(fixtureBarn)
            ),
            SendCase(
                "PLS",
                PleiepengerLivetsSluttfaseRoutes.Urls.SendEksisterendeSøknad,
                PleiepengerLivetsSluttfaseRoutes.Urls.OppdaterEksisterendeSøknad,
                { LesFraFilUtil.søknadFraFrontendPls() },
                { mappeService.forsteInnsendingPls(nySøknad).søknadId },
                listOf(pleietrengendeIdent),
                listOf(fixtureBarn)
            ),
            SendCase(
                "OLP",
                OpplaeringspengerRoutes.Urls.SendEksisterendeSøknad,
                OpplaeringspengerRoutes.Urls.OppdaterEksisterendeSøknad,
                { olpFixture() },
                { mappeService.førsteInnsendingOlp(nySøknad).søknadId },
                listOf(pleietrengendeIdent),
                listOf(fixtureBarn)
            ),
            SendCase(
                "Korrigering av inntektsmelding",
                KorrigeringInntektsmeldingRoutes.Urls.SendEksisterendeSøknad,
                KorrigeringInntektsmeldingRoutes.Urls.OppdaterEksisterendeSøknad,
                { LesFraFilUtil.søknadFraFrontendOms() },
                { mappeService.førsteInnsendingKorrigeringIm(nySøknad).søknadId },
                emptyList(),
                emptyList()
            ),
            SendCase(
                "Omsorgspenger utbetaling",
                OmsorgspengerutbetalingRoutes.Urls.SendEksisterendeSøknad,
                OmsorgspengerutbetalingRoutes.Urls.OppdaterEksisterendeSøknad,
                { LesFraFilUtil.søknadFraFrontendOmsUt() },
                { mappeService.førsteInnsendingOmsorgspengerutbetaling(nySøknad).søknadId },
                emptyList(),
                listOf(fixtureBarn)
            ),
            SendCase(
                "Omsorgspenger kronisk sykt barn",
                OmsorgspengerKroniskSyktBarnRoutes.Urls.SendEksisterendeSøknad,
                OmsorgspengerKroniskSyktBarnRoutes.Urls.OppdaterEksisterendeSøknad,
                { LesFraFilUtil.søknadFraFrontendOmsKSB() },
                { mappeService.førsteInnsendingOmsKSB(nySøknad).søknadId },
                listOf(pleietrengendeIdent),
                listOf(fixtureBarn)
            ),
            SendCase(
                "Omsorgspenger midlertidig alene",
                OmsorgspengerMidlertidigAleneRoutes.Urls.SendEksisterendeSøknad,
                OmsorgspengerMidlertidigAleneRoutes.Urls.OppdaterEksisterendeSøknad,
                { LesFraFilUtil.søknadFraFrontendOmsMA() },
                { mappeService.førsteInnsendingOmsMA(midlertidigAlene).søknadId },
                listOf(pleietrengendeIdent),
                listOf(fixtureBarn, "33333333333", "44444444444")
            ),
            SendCase(
                "Omsorgspenger alene om omsorgen",
                OmsorgspengerAleneOmsorgRoutes.Urls.SendEksisterendeSøknad,
                OmsorgspengerAleneOmsorgRoutes.Urls.OppdaterEksisterendeSøknad,
                { LesFraFilUtil.søknadFraFrontendOmsAO() },
                { mappeService.førsteInnsendingOmsAO(nySøknad).søknadId },
                listOf(pleietrengendeIdent),
                listOf(fixtureBarn)
            )
        )
    }

    private fun olpFixture(): MutableMap<String, Any?> {
        val fixture = mapper.convertValue<OpplaeringspengerSøknadDto>(LesFraFilUtil.søknadFraFrontendOlpFull())
        val periode = requireNotNull(fixture.soeknadsperiode).first()
        val komplett = fixture.copy(
            kurs = requireNotNull(fixture.kurs).copy(
                kursperioder = listOf(OpplaeringspengerSøknadDto.KursPeriode(periode = periode))
            )
        )
        return mapper.convertValue(komplett)
    }

    private data class SendCase(
        val navn: String,
        val sendPath: String,
        val oppdaterPath: String,
        val fixture: () -> MutableMap<String, Any?>,
        val opprett: suspend () -> String,
        val opprettet: List<String>,
        val etterUtfylling: List<String>,
        val søknadId: String = ""
    )
}
