package no.nav.k9punsj.tilgangskontroll

import com.fasterxml.jackson.module.kotlin.convertValue
import com.ninjasquad.springmockk.MockkBean
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.runBlocking
import no.nav.k9punsj.AbstractContainerBaseTest
import no.nav.k9punsj.domenetjenester.MappeService
import no.nav.k9punsj.domenetjenester.PersonService
import no.nav.k9punsj.domenetjenester.repository.SøknadRepository
import no.nav.k9punsj.felles.dto.OpprettNySøknad
import no.nav.k9punsj.felles.dto.SøknadEntitet
import no.nav.k9punsj.integrasjoner.k9sak.K9SakService
import no.nav.k9punsj.journalpost.JournalpostRepository
import no.nav.k9punsj.korrigeringinntektsmelding.KorrigeringInntektsmeldingDto
import no.nav.k9punsj.korrigeringinntektsmelding.KorrigeringInntektsmeldingRoutes
import no.nav.k9punsj.omsorgspengeraleneomsorg.OmsorgspengerAleneOmsorgRoutes
import no.nav.k9punsj.omsorgspengeraleneomsorg.OmsorgspengerAleneOmsorgSøknadDto
import no.nav.k9punsj.omsorgspengerkronisksyktbarn.OmsorgspengerKroniskSyktBarnRoutes
import no.nav.k9punsj.omsorgspengerkronisksyktbarn.OmsorgspengerKroniskSyktBarnSøknadDto
import no.nav.k9punsj.omsorgspengermidlertidigalene.NyOmsMASøknad
import no.nav.k9punsj.omsorgspengermidlertidigalene.OmsorgspengerMidlertidigAleneRoutes
import no.nav.k9punsj.omsorgspengermidlertidigalene.OmsorgspengerMidlertidigAleneSøknadDto
import no.nav.k9punsj.omsorgspengerutbetaling.OmsorgspengerutbetalingRoutes
import no.nav.k9punsj.omsorgspengerutbetaling.OmsorgspengerutbetalingSøknadDto
import no.nav.k9punsj.opplaeringspenger.OpplaeringspengerRoutes
import no.nav.k9punsj.opplaeringspenger.OpplaeringspengerSøknadDto
import no.nav.k9punsj.pleiepengerlivetssluttfase.PleiepengerLivetsSluttfaseRoutes
import no.nav.k9punsj.pleiepengerlivetssluttfase.PleiepengerLivetsSluttfaseSøknadDto
import no.nav.k9punsj.tilgangskontroll.abac.IPepClient
import no.nav.k9punsj.util.IdGenerator
import no.nav.k9punsj.util.LesFraFilUtil
import no.nav.k9punsj.utils.objectMapper
import no.nav.k9punsj.wiremock.JournalpostIds
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import java.time.LocalDate

internal class RemainingSoknadAuthorizationTest : AbstractContainerBaseTest() {

    @MockkBean
    private lateinit var pepClient: IPepClient

    @MockkBean
    private lateinit var k9SakService: K9SakService

    @Autowired
    private lateinit var mappeService: MappeService

    @Autowired
    private lateinit var soknadRepository: SøknadRepository

    @Autowired
    private lateinit var journalpostRepository: JournalpostRepository

    @Autowired
    private lateinit var personService: PersonService

    private val mapper = objectMapper()
    private val norskIdent = "02030050163"
    private val forgedIdent = "01010050023"
    private val pleietrengendeIdent = "17420373147"
    private val changedMottattDato = LocalDate.of(2021, 3, 4)
    private val concurrentMottattDato = LocalDate.of(2019, 1, 2)
    private val previousSaksbehandler = "forrige-saksbehandler"
    private val concurrentSaksbehandler = "samtidig-saksbehandler"
    private val utkastEndretDetail = "Søknaden ble endret. Hent søknaden på nytt."

    @BeforeEach
    fun allowReadsAndWrites() {
        stubLesetilgang(true)
        stubSendInnTilgang(true)
        coEvery { k9SakService.hentPerioderSomFinnesIK9ForSaksnummer(any()) } returns emptyList()
    }

    @AfterEach
    fun cleanDatabase() {
        cleanUpDB()
    }

    @Test
    fun `Lesing av enkeltsøknad autoriserer og mapper lagret søker for alle gjenværende søknadstyper`(): Unit =
        runBlocking {
            val cases = createApplications()
            cases.forEach { case ->
                val original = soknadRepository.hentSøknad(case.søknadId)!!
                soknadRepository.oppdaterSøknad(
                    original.copy(
                        søknad = original.søknad!!.toMutableMap().apply { put("soekerId", null) }
                    )
                )

                webTestClient.get()
                    .uri("/api${case.readPath.substringBefore("/{")}/${case.søknadId}")
                    .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
                    .exchange()
                    .expectStatus().isOk
                    .expectBody()
                    .jsonPath("$.soeknadId").isEqualTo(case.søknadId)
                    .jsonPath("$.soekerId").isEqualTo(norskIdent)

                verifiserLesetilgang(case.relaterte, case.readPath)
            }
        }

    @Test
    fun `Avvist lesing av enkeltsøknad avslører ikke søknaden`(): Unit = runBlocking {
        stubLesetilgang(false)
        createApplications().forEach { case ->
            webTestClient.get()
                .uri("/api${case.readPath.substringBefore("/{")}/${case.søknadId}")
                .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
                .exchange()
                .expectStatus().isForbidden
                .expectBody(String::class.java)
                .consumeWith {
                    assertThat(it.responseBody).doesNotContain(norskIdent, case.søknadId)
                }

            verifiserLesetilgang(case.relaterte, case.readPath)
        }
    }

    @Test
    fun `Avviste skriveoperasjoner endrer ingen data og gir ingen sideeffekter for alle gjenværende søknadstyper`(): Unit =
        runBlocking {
            stubSendInnTilgang(false)
            val cases = createApplications()
            cases.forEach { case ->
                markPreviousSaksbehandler(case.søknadId)
                val before = soknadRepository.hentSøknad(case.søknadId)!!
                val newJournalpostId = IdGenerator.nesteId()
                val body = changedRequestBody(case, newJournalpostId)

                webTestClient.put()
                    .uri("/api${case.updatePath}")
                    .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
                    .bodyValue(body)
                    .exchange()
                    .expectStatus().isForbidden

                webTestClient.post()
                    .uri("/api${case.validationPath}")
                    .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
                    .bodyValue(body)
                    .exchange()
                    .expectStatus().isForbidden

                assertUnchanged(case.søknadId, before)
                assertThat(journalpostRepository.journalpostIkkeEksisterer(newJournalpostId)).isTrue
                verifiserSendInnTilgang(case.relaterte, case.updatePath)
                verifiserSendInnTilgang(case.relaterte, case.validationPath)
            }
            coVerify { k9SakService wasNot Called }
        }

    @Test
    fun `Tillatt oppdatering av utkast lagrer endringen for lagret søker for alle gjenværende søknadstyper`(): Unit =
        runBlocking {
            val cases = createApplications()
            val aktørId = personService.finnPersonVedNorskIdent(norskIdent)!!.aktørId
            cases.forEach { case ->
                markPreviousSaksbehandler(case.søknadId)
                val before = soknadRepository.hentSøknad(case.søknadId)!!
                assertThat(mottattDato(before)).isNotEqualTo(changedMottattDato)
                val newJournalpostId = IdGenerator.nesteId()

                webTestClient.put()
                    .uri("/api${case.updatePath}")
                    .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
                    .bodyValue(changedRequestBody(case, newJournalpostId))
                    .exchange()
                    .expectStatus().isOk
                    .expectBody()
                    .jsonPath("$.soekerId").isEqualTo(norskIdent)

                val after = soknadRepository.hentSøknad(case.søknadId)!!
                assertThat(after.søknad!!["soekerId"]).isEqualTo(norskIdent)
                assertThat(mottattDato(after)).isEqualTo(changedMottattDato)
                assertThat(journalposter(after)).contains(JournalpostIds.FerdigstiltMedSaksnummer, newJournalpostId)
                assertThat(after.endret_av).isNotEqualTo(before.endret_av)
                val journalpost = journalpostRepository.hentHvis(newJournalpostId)
                assertThat(journalpost).isNotNull
                assertThat(journalpost!!.aktørId).isEqualTo(aktørId)
                verifiserSendInnTilgang(case.relaterte, case.updatePath)
            }
        }

    @Test
    fun `Oppdatering av utkast gir 409 og beholder samtidig endring når utkastet endres under forespørselen`(): Unit =
        runBlocking {
            val cases = createApplications()
            cases.forEach { case ->
                changeDraftConcurrentlyDuringAuthorization(case.søknadId)
                val newJournalpostId = IdGenerator.nesteId()

                webTestClient.put()
                    .uri("/api${case.updatePath}")
                    .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
                    .bodyValue(changedRequestBody(case, newJournalpostId))
                    .exchange()
                    .expectStatus().isEqualTo(409)
                    .expectBody()
                    .jsonPath("$.detail").isEqualTo(utkastEndretDetail)

                assertConcurrentChangeKept(case.søknadId)
                assertThat(journalpostRepository.journalpostIkkeEksisterer(newJournalpostId)).isTrue
            }
        }

    @Test
    fun `Innsendte søknader avviser fortsatt oppdatering uten å endre data`(): Unit = runBlocking {
        val cases = createApplications()
        cases.forEach { case ->
            soknadRepository.markerSomSendtInn(case.søknadId)
            val before = soknadRepository.hentSøknad(case.søknadId)!!
            assertThat(before.sendtInn).isTrue
            val newJournalpostId = IdGenerator.nesteId()

            webTestClient.put()
                .uri("/api${case.updatePath}")
                .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
                .bodyValue(changedRequestBody(case, newJournalpostId))
                .exchange()
                .expectStatus().isBadRequest

            assertUnchanged(case.søknadId, before)
            assertThat(soknadRepository.hentSøknad(case.søknadId)!!.sendtInn).isTrue
            assertThat(journalpostRepository.journalpostIkkeEksisterer(newJournalpostId)).isTrue
        }
    }

    @Test
    fun `Autorisert OLP-validering lagrer gyldig utkast med lagret søker`(): Unit = runBlocking {
        val (søknadId, validDraft) = createValidOlpDraft()
        markPreviousSaksbehandler(søknadId)
        val before = soknadRepository.hentSøknad(søknadId)!!
        assertThat(before.søknad?.get("kurs")).isNull()

        webTestClient.post()
            .uri("/api${OpplaeringspengerRoutes.Urls.ValiderSøknad}")
            .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
            .bodyValue(validDraft)
            .exchange()
            .expectStatus().isAccepted

        val persisted = soknadRepository.hentSøknad(søknadId)!!
        assertThat(persisted.søknad!!["soekerId"]).isEqualTo(norskIdent)
        assertThat(persisted.søknad["soeknadId"]).isEqualTo(søknadId)
        val persistedDraft = mapper.convertValue<OpplaeringspengerSøknadDto>(persisted.søknad)
        assertThat(persistedDraft.kurs).isNotNull
        assertThat(persistedDraft.kurs).isEqualTo(validDraft.kurs)
        assertThat(persisted.endret_av).isNotEqualTo(before.endret_av)
        verifiserSendInnTilgang(listOf(pleietrengendeIdent, "22222222222"), OpplaeringspengerRoutes.Urls.ValiderSøknad)
    }

    @Test
    fun `OLP-validering gir 409 og beholder samtidig endring når utkastet endres under forespørselen`(): Unit =
        runBlocking {
            val (søknadId, validDraft) = createValidOlpDraft()
            changeDraftConcurrentlyDuringAuthorization(søknadId)

            webTestClient.post()
                .uri("/api${OpplaeringspengerRoutes.Urls.ValiderSøknad}")
                .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
                .bodyValue(validDraft)
                .exchange()
                .expectStatus().isEqualTo(409)
                .expectBody()
                .jsonPath("$.detail").isEqualTo(utkastEndretDetail)

            assertConcurrentChangeKept(søknadId)
            assertThat(soknadRepository.hentSøknad(søknadId)!!.søknad!!["kurs"]).isNull()
        }

    @Test
    fun `OLP-validering av innsendt søknad gir fortsatt 202 uten å endre data`(): Unit = runBlocking {
        val (søknadId, validDraft) = createValidOlpDraft()
        soknadRepository.markerSomSendtInn(søknadId)
        val before = soknadRepository.hentSøknad(søknadId)!!

        webTestClient.post()
            .uri("/api${OpplaeringspengerRoutes.Urls.ValiderSøknad}")
            .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
            .bodyValue(validDraft)
            .exchange()
            .expectStatus().isAccepted

        assertUnchanged(søknadId, before)
        assertThat(soknadRepository.hentSøknad(søknadId)!!.søknad!!["kurs"]).isNull()
    }

    @Test
    fun `Validering av midlertidig alene gir 202 for lagret søker uten å lagre utkastet`(): Unit =
        runBlocking {
            val ident = "02022352122"
            val journalpostId = IdGenerator.nesteId()
            val created = mappeService.førsteInnsendingOmsMA(
                NyOmsMASøknad(
                    norskIdent = ident,
                    journalpostId = journalpostId,
                    barn = listOf(OmsorgspengerMidlertidigAleneSøknadDto.BarnDto("01010050023", null)),
                    k9saksnummer = null
                )
            )
            val draft = fixtureDraft(LesFraFilUtil.søknadFraFrontendOmsMA(), ident, journalpostId, created.søknadId)
            saveDraftThroughApi(OmsorgspengerMidlertidigAleneRoutes.Urls.OppdaterEksisterendeSøknad, draft)

            assertValidationLeavesDraftUnchanged(
                søknadId = created.søknadId,
                ident = ident,
                validationPath = OmsorgspengerMidlertidigAleneRoutes.Urls.ValiderSøknad,
                draft = draft,
                forventedeRelaterte = listOf("22222222222", "33333333333", "44444444444")
            )
        }

    @Test
    fun `Validering av alene om omsorgen gir 202 for lagret søker uten å lagre utkastet`(): Unit =
        runBlocking {
            val ident = "02020050123"
            val journalpostId = IdGenerator.nesteId()
            val created = mappeService.førsteInnsendingOmsAO(
                OpprettNySøknad(
                    norskIdent = ident,
                    journalpostId = journalpostId,
                    pleietrengendeIdent = "01010050023",
                    annenPart = null,
                    k9saksnummer = "ABC123"
                )
            )
            val draft = fixtureDraft(LesFraFilUtil.søknadFraFrontendOmsAO(), ident, journalpostId, created.søknadId)
            saveDraftThroughApi(OmsorgspengerAleneOmsorgRoutes.Urls.OppdaterEksisterendeSøknad, draft)

            assertValidationLeavesDraftUnchanged(
                søknadId = created.søknadId,
                ident = ident,
                validationPath = OmsorgspengerAleneOmsorgRoutes.Urls.ValiderSøknad,
                draft = draft,
                forventedeRelaterte = listOf("22222222222")
            )
        }

    private suspend fun assertValidationLeavesDraftUnchanged(
        søknadId: String,
        ident: String,
        validationPath: String,
        draft: MutableMap<String, Any?>,
        forventedeRelaterte: List<String>
    ) {
        markPreviousSaksbehandler(søknadId)
        val before = soknadRepository.hentSøknad(søknadId)!!
        val changedDraft = draft.toMutableMap().apply {
            put("soekerId", forgedIdent)
            put("mottattDato", changedMottattDato.toString())
            put("journalposter", journalposter(before) + IdGenerator.nesteId())
        }

        webTestClient.post()
            .uri("/api$validationPath")
            .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
            .bodyValue(changedDraft)
            .exchange()
            .expectStatus().isAccepted
            .expectBody()
            .jsonPath("$.søker.norskIdentitetsnummer").isEqualTo(ident)

        assertUnchanged(søknadId, before)
        verifiserSendInnTilgang(forventedeRelaterte, validationPath, ident)
    }

    private fun fixtureDraft(
        fixture: MutableMap<String, Any?>,
        ident: String,
        journalpostId: String,
        søknadId: String
    ): MutableMap<String, Any?> = fixture.apply {
        put("soekerId", ident)
        put("journalposter", listOf(journalpostId))
        put("soeknadId", søknadId)
    }

    private fun saveDraftThroughApi(updatePath: String, draft: Map<String, Any?>) {
        webTestClient.put()
            .uri("/api$updatePath")
            .header(HttpHeaders.AUTHORIZATION, saksbehandlerAuthorizationHeader)
            .bodyValue(draft)
            .exchange()
            .expectStatus().isOk
    }

    private suspend fun createValidOlpDraft(): Pair<String, OpplaeringspengerSøknadDto> {
        val journalpostId = JournalpostIds.FerdigstiltMedSaksnummer
        val storedApplication = mappeService.førsteInnsendingOlp(
            OpprettNySøknad(
                norskIdent = norskIdent,
                journalpostId = journalpostId,
                k9saksnummer = "ABC123",
                pleietrengendeIdent = pleietrengendeIdent
            )
        )
        val fixture = mapper.convertValue<OpplaeringspengerSøknadDto>(
            LesFraFilUtil.søknadFraFrontendOlpFull()
        )
        val period = requireNotNull(fixture.soeknadsperiode).first()
        val validDraft = fixture.copy(
            soeknadId = storedApplication.søknadId,
            soekerId = forgedIdent,
            journalposter = listOf(journalpostId),
            k9saksnummer = storedApplication.k9saksnummer,
            kurs = requireNotNull(fixture.kurs).copy(
                kursperioder = listOf(OpplaeringspengerSøknadDto.KursPeriode(periode = period))
            )
        )
        return storedApplication.søknadId to validDraft
    }

    private fun changedRequestBody(case: AuthorizationCase, newJournalpostId: String): Map<String, Any?> =
        mapper.convertValue<MutableMap<String, Any?>>(case.requestBody).apply {
            put("mottattDato", changedMottattDato.toString())
            put("journalposter", listOf(JournalpostIds.FerdigstiltMedSaksnummer, newJournalpostId))
        }

    private suspend fun markPreviousSaksbehandler(søknadId: String) {
        val current = soknadRepository.hentSøknad(søknadId)!!
        soknadRepository.oppdaterSøknad(current.copy(endret_av = previousSaksbehandler))
    }

    private fun changeDraftConcurrentlyDuringAuthorization(søknadId: String) {
        val endreUtkast: suspend () -> Boolean = {
            val current = soknadRepository.hentSøknad(søknadId)!!
            soknadRepository.oppdaterSøknad(
                current.copy(
                    søknad = current.søknad!!.toMutableMap().apply {
                        put("mottattDato", concurrentMottattDato.toString())
                    },
                    endret_av = concurrentSaksbehandler
                )
            )
            true
        }
        coEvery { pepClient.harSendeInnTilgang(any<String>(), any()) } coAnswers { endreUtkast() }
        coEvery { pepClient.harSendeInnTilgang(any<List<String>>(), any(), any()) } coAnswers { endreUtkast() }
    }

    private fun stubLesetilgang(tilgang: Boolean) {
        coEvery { pepClient.harLesetilgang(any<String>(), any()) } returns tilgang
        coEvery { pepClient.harLesetilgang(any<List<String>>(), any(), any()) } returns tilgang
    }

    private fun stubSendInnTilgang(tilgang: Boolean) {
        coEvery { pepClient.harSendeInnTilgang(any<String>(), any()) } returns tilgang
        coEvery { pepClient.harSendeInnTilgang(any<List<String>>(), any(), any()) } returns tilgang
    }

    private fun verifiserLesetilgang(relaterte: List<String>, url: String) {
        val identer = listOf(norskIdent) + relaterte
        if (relaterte.isEmpty()) {
            coVerify(exactly = 1) { pepClient.harLesetilgang(norskIdent, url) }
        } else {
            coVerify(exactly = 1) { pepClient.harLesetilgang(identer, identer, url) }
        }
    }

    private fun verifiserSendInnTilgang(relaterte: List<String>, url: String, søker: String = norskIdent) {
        val identer = listOf(søker) + relaterte
        if (relaterte.isEmpty()) {
            coVerify(exactly = 1) { pepClient.harSendeInnTilgang(søker, url) }
        } else {
            coVerify(exactly = 1) { pepClient.harSendeInnTilgang(identer, identer, url) }
        }
    }

    private suspend fun assertConcurrentChangeKept(søknadId: String) {
        val after = soknadRepository.hentSøknad(søknadId)!!
        assertThat(mottattDato(after)).isEqualTo(concurrentMottattDato)
        assertThat(after.endret_av).contains(concurrentSaksbehandler)
        assertThat(journalposter(after)).containsExactly(JournalpostIds.FerdigstiltMedSaksnummer)
    }

    private suspend fun assertUnchanged(søknadId: String, before: SøknadEntitet) {
        val after = soknadRepository.hentSøknad(søknadId)!!
        assertThat(after.søknad).isEqualTo(before.søknad)
        assertThat(after.journalposter).isEqualTo(before.journalposter)
        assertThat(after.endret_av).isEqualTo(before.endret_av)
        assertThat(after.sendtInn).isEqualTo(before.sendtInn)
    }

    private fun mottattDato(entitet: SøknadEntitet): LocalDate? =
        entitet.søknad?.get("mottattDato")?.let { mapper.convertValue<LocalDate>(it) }

    private fun journalposter(entitet: SøknadEntitet): List<String> =
        (entitet.journalposter?.get("journalposter") as? List<*>).orEmpty().flatMap {
            if (it is List<*>) it.map(Any?::toString) else listOf(it.toString())
        }

    private suspend fun createApplications(): List<AuthorizationCase> {
        val journalpostId = JournalpostIds.FerdigstiltMedSaksnummer
        val opprettNySøknad = OpprettNySøknad(
            norskIdent = norskIdent,
            journalpostId = journalpostId,
            k9saksnummer = "ABC123",
            pleietrengendeIdent = pleietrengendeIdent
        )
        val pls = mappeService.forsteInnsendingPls(opprettNySøknad)
        val olp = mappeService.førsteInnsendingOlp(opprettNySøknad)
        val oms = mappeService.førsteInnsendingKorrigeringIm(opprettNySøknad)
        val omsUt = mappeService.førsteInnsendingOmsorgspengerutbetaling(opprettNySøknad)
        val omsKsb = mappeService.førsteInnsendingOmsKSB(opprettNySøknad)
        val omsMa = mappeService.førsteInnsendingOmsMA(
            NyOmsMASøknad(
                norskIdent = norskIdent,
                journalpostId = journalpostId,
                barn = listOf(OmsorgspengerMidlertidigAleneSøknadDto.BarnDto(pleietrengendeIdent, null)),
                k9saksnummer = "ABC123"
            )
        )
        val omsAo = mappeService.førsteInnsendingOmsAO(opprettNySøknad)

        return listOf(
            AuthorizationCase(
                pls.søknadId,
                PleiepengerLivetsSluttfaseRoutes.Urls.HenteSøknad,
                PleiepengerLivetsSluttfaseRoutes.Urls.OppdaterEksisterendeSøknad,
                PleiepengerLivetsSluttfaseRoutes.Urls.ValiderSøknad,
                mapper.convertValue<PleiepengerLivetsSluttfaseSøknadDto>(pls.søknad!!).copy(soekerId = forgedIdent),
                listOf(pleietrengendeIdent)
            ),
            AuthorizationCase(
                olp.søknadId,
                OpplaeringspengerRoutes.Urls.HenteSøknad,
                OpplaeringspengerRoutes.Urls.OppdaterEksisterendeSøknad,
                OpplaeringspengerRoutes.Urls.ValiderSøknad,
                mapper.convertValue<OpplaeringspengerSøknadDto>(olp.søknad!!).copy(soekerId = forgedIdent),
                listOf(pleietrengendeIdent)
            ),
            AuthorizationCase(
                oms.søknadId,
                KorrigeringInntektsmeldingRoutes.Urls.HenteSøknad,
                KorrigeringInntektsmeldingRoutes.Urls.OppdaterEksisterendeSøknad,
                KorrigeringInntektsmeldingRoutes.Urls.ValiderSøknad,
                mapper.convertValue<KorrigeringInntektsmeldingDto>(oms.søknad!!).copy(soekerId = forgedIdent)
            ),
            AuthorizationCase(
                omsUt.søknadId,
                OmsorgspengerutbetalingRoutes.Urls.HenteSøknad,
                OmsorgspengerutbetalingRoutes.Urls.OppdaterEksisterendeSøknad,
                OmsorgspengerutbetalingRoutes.Urls.ValiderSøknad,
                mapper.convertValue<OmsorgspengerutbetalingSøknadDto>(omsUt.søknad!!).copy(soekerId = forgedIdent)
            ),
            AuthorizationCase(
                omsKsb.søknadId,
                OmsorgspengerKroniskSyktBarnRoutes.Urls.HenteSøknad,
                OmsorgspengerKroniskSyktBarnRoutes.Urls.OppdaterEksisterendeSøknad,
                OmsorgspengerKroniskSyktBarnRoutes.Urls.ValiderSøknad,
                mapper.convertValue<OmsorgspengerKroniskSyktBarnSøknadDto>(omsKsb.søknad!!).copy(soekerId = forgedIdent),
                listOf(pleietrengendeIdent)
            ),
            AuthorizationCase(
                omsMa.søknadId,
                OmsorgspengerMidlertidigAleneRoutes.Urls.HenteSøknad,
                OmsorgspengerMidlertidigAleneRoutes.Urls.OppdaterEksisterendeSøknad,
                OmsorgspengerMidlertidigAleneRoutes.Urls.ValiderSøknad,
                mapper.convertValue<OmsorgspengerMidlertidigAleneSøknadDto>(omsMa.søknad!!).copy(soekerId = forgedIdent),
                listOf(pleietrengendeIdent)
            ),
            AuthorizationCase(
                omsAo.søknadId,
                OmsorgspengerAleneOmsorgRoutes.Urls.HenteSøknad,
                OmsorgspengerAleneOmsorgRoutes.Urls.OppdaterEksisterendeSøknad,
                OmsorgspengerAleneOmsorgRoutes.Urls.ValiderSøknad,
                mapper.convertValue<OmsorgspengerAleneOmsorgSøknadDto>(omsAo.søknad!!).copy(soekerId = forgedIdent),
                listOf(pleietrengendeIdent)
            )
        )
    }

    private data class AuthorizationCase(
        val søknadId: String,
        val readPath: String,
        val updatePath: String,
        val validationPath: String,
        val requestBody: Any,
        val relaterte: List<String> = emptyList()
    )
}
