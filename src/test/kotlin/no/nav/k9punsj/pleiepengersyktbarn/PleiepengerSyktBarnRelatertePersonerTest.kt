package no.nav.k9punsj.pleiepengersyktbarn

import com.ninjasquad.springmockk.MockkBean
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.runBlocking
import no.nav.k9punsj.AbstractContainerBaseTest
import no.nav.k9punsj.domenetjenester.repository.SøknadRepository
import no.nav.k9punsj.felles.dto.OpprettNySøknad
import no.nav.k9punsj.felles.dto.SendSøknad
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
import org.springframework.test.web.reactive.server.WebTestClient

internal class PleiepengerSyktBarnRelatertePersonerTest : AbstractContainerBaseTest() {

    @MockkBean
    private lateinit var pepClient: IPepClient

    @MockkBean
    private lateinit var k9SakService: K9SakService

    @Autowired
    private lateinit var soknadRepository: SøknadRepository

    @Autowired
    private lateinit var journalpostRepository: JournalpostRepository

    private val uri = "/api/pleiepenger-sykt-barn-soknad"
    private val søker = "02030050163"
    private val beskyttetBarn = "17420373147"
    private val annetBarn = "24420167209"
    private val fixtureBarn = "22222222222"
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
    fun `Lesing nektes når barnet er beskyttet selv om søker har tilgang`(): Unit = runBlocking {
        val søknadId = opprettUtkast(barn = beskyttetBarn)
        nektet += beskyttetBarn

        webTestClient.get().uri("$uri/mappe/$søknadId").medAuth().exchange()
            .expectStatus().isForbidden
            .expectBody(String::class.java)
            .consumeWith { assertThat(it.responseBody).doesNotContain(beskyttetBarn, søker, søknadId) }

        coVerify(exactly = 1) {
            pepClient.harLesetilgang(listOf(søker, beskyttetBarn), listOf(søker, beskyttetBarn), PleiepengerSyktBarnRoutes.Urls.HenteSøknad)
        }
    }

    @Test
    fun `Lesing med tilgang til søker og barn returnerer søknaden og sjekker begge personene`(): Unit = runBlocking {
        val søknadId = opprettUtkast(barn = beskyttetBarn)

        webTestClient.get().uri("$uri/mappe/$søknadId").medAuth().exchange()
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.barn.norskIdent").isEqualTo(beskyttetBarn)

        coVerify(exactly = 1) {
            pepClient.harLesetilgang(listOf(søker, beskyttetBarn), listOf(søker, beskyttetBarn), PleiepengerSyktBarnRoutes.Urls.HenteSøknad)
        }
    }

    @Test
    fun `Lesing nektes når søker er nektet selv om barnet er tillatt`(): Unit = runBlocking {
        val søknadId = opprettUtkast(barn = beskyttetBarn)
        nektet += søker

        webTestClient.get().uri("$uri/mappe/$søknadId").medAuth().exchange()
            .expectStatus().isForbidden
    }

    @Test
    fun `Utkast uten barn og barn med kun fødselsdato sjekker bare søker`(): Unit = runBlocking {
        val utenBarn = opprettUtkast()
        val medFødselsdato = opprettUtkast(journalpostId = "psb-relatert-fodselsdato")
        val lagret = soknadRepository.hentSøknad(medFødselsdato)!!
        soknadRepository.oppdaterSøknad(
            lagret.copy(
                søknad = (lagret.søknad ?: mutableMapOf()).toMutableMap().apply {
                    put("barn", mapOf("norskIdent" to null, "foedselsdato" to "2020-01-01"))
                }
            )
        )

        webTestClient.get().uri("$uri/mappe/$utenBarn").medAuth().exchange().expectStatus().isOk
        webTestClient.get().uri("$uri/mappe/$medFødselsdato").medAuth().exchange().expectStatus().isOk

        coVerify(exactly = 2) {
            pepClient.harLesetilgang(søker, PleiepengerSyktBarnRoutes.Urls.HenteSøknad)
        }
        coVerify(exactly = 0) { pepClient.harLesetilgang(any<List<String>>(), any(), any()) }
    }

    @Test
    fun `Oppdatering nektes når lagret barn er beskyttet selv om input fjerner eller erstatter barnet`(): Unit = runBlocking {
        val søknadId = opprettUtkast(barn = beskyttetBarn)
        val lagretFør = soknadRepository.hentSøknad(søknadId)!!
        nektet += beskyttetBarn

        listOf<Map<String, Any?>?>(null, mapOf("norskIdent" to annetBarn)).forEach { barn ->
            oppdater(søknadMed(søknadId, barn)).expectStatus().isForbidden
                .expectBody(String::class.java)
                .consumeWith { assertThat(it.responseBody).doesNotContain(beskyttetBarn, annetBarn, søknadId) }
        }

        val lagretEtter = soknadRepository.hentSøknad(søknadId)!!
        assertThat(lagretEtter.søknad).isEqualTo(lagretFør.søknad)
        assertThat(lagretEtter.journalposter).isEqualTo(lagretFør.journalposter)
    }

    @Test
    fun `Oppdatering nektes når nytt barn er beskyttet og lagrer ingenting`(): Unit = runBlocking {
        val søknadId = opprettUtkast()
        val lagretFør = soknadRepository.hentSøknad(søknadId)!!
        nektet += beskyttetBarn

        oppdater(søknadMed(søknadId, mapOf("norskIdent" to beskyttetBarn))).expectStatus().isForbidden
            .expectBody(String::class.java)
            .consumeWith { assertThat(it.responseBody).doesNotContain(beskyttetBarn, søknadId) }

        val lagretEtter = soknadRepository.hentSøknad(søknadId)!!
        assertThat(lagretEtter.søknad).isEqualTo(lagretFør.søknad)
        assertThat(lagretEtter.journalposter).isEqualTo(lagretFør.journalposter)
        coVerify(exactly = 1) {
            pepClient.harSendeInnTilgang(
                listOf(søker, beskyttetBarn),
                listOf(søker, beskyttetBarn),
                PleiepengerSyktBarnRoutes.Urls.OppdaterEksisterendeSøknad
            )
        }
    }

    @Test
    fun `Oppdatering med samme barn lagret og sendt sjekker hver person en gang`(): Unit = runBlocking {
        val søknadId = opprettUtkast(barn = beskyttetBarn)

        oppdater(søknadMed(søknadId, mapOf("norskIdent" to beskyttetBarn))).expectStatus().isOk

        coVerify(exactly = 1) {
            pepClient.harSendeInnTilgang(
                listOf(søker, beskyttetBarn),
                listOf(søker, beskyttetBarn),
                PleiepengerSyktBarnRoutes.Urls.OppdaterEksisterendeSøknad
            )
        }
        coVerify(exactly = 0) { pepClient.harSendeInnTilgang(any<String>(), any()) }
    }

    @Test
    fun `Oppdatering uten tilgang til lagret barn gir ikke tilgang til å bytte til tillatt barn`(): Unit = runBlocking {
        val søknadId = opprettUtkast(barn = beskyttetBarn)
        nektet += beskyttetBarn

        oppdater(søknadMed(søknadId, mapOf("norskIdent" to annetBarn))).expectStatus().isForbidden

        coVerify(exactly = 1) {
            pepClient.harSendeInnTilgang(
                listOf(søker, beskyttetBarn, annetBarn),
                listOf(søker, beskyttetBarn, annetBarn),
                PleiepengerSyktBarnRoutes.Urls.OppdaterEksisterendeSøknad
            )
        }
    }

    @Test
    fun `Validering nektes når barnet er beskyttet og gjør ingen oppslag eller lagring`(): Unit = runBlocking {
        val søknadId = opprettUtkast(barn = fixtureBarn)
        val lagretFør = soknadRepository.hentSøknad(søknadId)!!
        nektet += fixtureBarn

        valider(fixtureSøknad(søknadId)).expectStatus().isForbidden
            .expectBody(String::class.java)
            .consumeWith { assertThat(it.responseBody).doesNotContain(fixtureBarn, søknadId) }

        assertThat(soknadRepository.hentSøknad(søknadId)!!.søknad).isEqualTo(lagretFør.søknad)
        coVerify(exactly = 0) { k9SakService.hentPerioderSomFinnesIK9ForSaksnummer(any()) }
        coVerify(exactly = 1) {
            pepClient.harSendeInnTilgang(
                listOf(søker, fixtureBarn),
                listOf(søker, fixtureBarn),
                PleiepengerSyktBarnRoutes.Urls.ValiderSøknad
            )
        }
    }

    @Test
    fun `Validering med tilgang til søker og barn lagrer utkastet`(): Unit = runBlocking {
        val søknadId = opprettUtkast(barn = fixtureBarn)

        valider(fixtureSøknad(søknadId)).expectStatus().isAccepted

        assertThat(soknadRepository.hentSøknad(søknadId)!!.søknad).isNotNull
    }

    @Test
    fun `Innsending nektes når lagret barn er beskyttet og gjør ingen nedstrøms kall`(): Unit = runBlocking {
        val søknadId = opprettUtkast(barn = beskyttetBarn)
        nektet += beskyttetBarn

        webTestClient.post().uri("$uri/send").medAuth()
            .bodyValue(SendSøknad(søker, søknadId)).exchange()
            .expectStatus().isForbidden
            .expectBody(String::class.java)
            .consumeWith { assertThat(it.responseBody).doesNotContain(beskyttetBarn, søknadId) }

        coVerify { k9SakService wasNot Called }
        assertThat(soknadRepository.hentSøknad(søknadId)!!.sendtInn).isFalse()
        coVerify(exactly = 1) {
            pepClient.harSendeInnTilgang(
                listOf(søker, beskyttetBarn),
                listOf(søker, beskyttetBarn),
                PleiepengerSyktBarnRoutes.Urls.SendEksisterendeSøknad
            )
        }
    }

    @Test
    fun `Opprettelse nektes når pleietrengende er beskyttet og oppretter ingen søknad`(): Unit = runBlocking {
        nektet += beskyttetBarn
        val journalpostId = "psb-relatert-opprett-nektet"

        nySøknad(journalpostId, beskyttetBarn).expectStatus().isForbidden
            .expectBody(String::class.java)
            .consumeWith { assertThat(it.responseBody).doesNotContain(beskyttetBarn, søker) }

        assertThat(journalpostRepository.hentHvis(journalpostId)).isNull()
        coVerify(exactly = 1) {
            pepClient.harSendeInnTilgang(
                listOf(søker, beskyttetBarn),
                listOf(søker, beskyttetBarn),
                PleiepengerSyktBarnRoutes.Urls.NySøknad
            )
        }
    }

    @Test
    fun `Opprettelse uten pleietrengende sjekker bare søker`(): Unit = runBlocking {
        nySøknad("psb-relatert-opprett-uten-barn", null).expectStatus().isCreated

        coVerify(exactly = 1) { pepClient.harSendeInnTilgang(søker, PleiepengerSyktBarnRoutes.Urls.NySøknad) }
        coVerify(exactly = 0) { pepClient.harSendeInnTilgang(any<List<String>>(), any(), any()) }
    }

    @Test
    fun `Feil fra PDP gir aldri tilgang`(): Unit = runBlocking {
        val søknadId = opprettUtkast(barn = beskyttetBarn)
        coEvery { pepClient.harLesetilgang(any<List<String>>(), any(), any()) } throws IllegalStateException("pdp nede")

        webTestClient.get().uri("$uri/mappe/$søknadId").medAuth().exchange()
            .expectStatus().is5xxServerError
            .expectBody(String::class.java)
            .consumeWith { assertThat(it.responseBody).doesNotContain(beskyttetBarn) }
    }

    private fun WebTestClient.RequestHeadersSpec<*>.medAuth() =
        header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)

    private fun WebTestClient.RequestBodySpec.medAuth() =
        header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)

    private fun nySøknad(journalpostId: String, barn: String?) = webTestClient.post()
        .uri(uri)
        .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
        .bodyValue(OpprettNySøknad(søker, journalpostId, "ABC123", barn, null))
        .exchange()

    private fun opprettUtkast(
        barn: String? = null,
        journalpostId: String = JournalpostIds.FerdigstiltMedSaksnummer
    ): String {
        val location = nySøknad(journalpostId, barn)
            .expectStatus().isCreated
            .expectBody().returnResult().responseHeaders.location!!
        return location.path.substringAfterLast("/")
    }

    private fun søknadMed(søknadId: String, barn: Map<String, Any?>?): SøknadJson =
        LesFraFilUtil.søknadFraFrontend().apply {
            put("soekerId", søker)
            put("soeknadId", søknadId)
            put("journalposter", arrayOf(JournalpostIds.FerdigstiltMedSaksnummer))
            put("barn", barn)
        }

    private fun fixtureSøknad(søknadId: String): SøknadJson =
        LesFraFilUtil.søknadFraFrontend().apply {
            put("soekerId", søker)
            put("soeknadId", søknadId)
            put("journalposter", arrayOf(JournalpostIds.FerdigstiltMedSaksnummer))
        }

    private fun oppdater(søknad: SøknadJson) = webTestClient.put()
        .uri("$uri/oppdater")
        .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
        .bodyValue(søknad)
        .exchange()

    private fun valider(søknad: SøknadJson) = webTestClient.post()
        .uri("$uri/valider")
        .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
        .bodyValue(søknad)
        .exchange()
}
