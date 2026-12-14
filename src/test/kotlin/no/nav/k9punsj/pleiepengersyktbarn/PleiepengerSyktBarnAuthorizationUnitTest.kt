package no.nav.k9punsj.pleiepengersyktbarn

import com.fasterxml.jackson.module.kotlin.convertValue
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import no.nav.k9punsj.akjonspunkter.AksjonspunktService
import no.nav.k9punsj.domenetjenester.MappeService
import no.nav.k9punsj.domenetjenester.PsbUtkastEndretException
import no.nav.k9punsj.domenetjenester.PersonService
import no.nav.k9punsj.domenetjenester.SoknadService
import no.nav.k9punsj.felles.dto.Person
import no.nav.k9punsj.felles.dto.SøknadEntitet
import no.nav.k9punsj.integrasjoner.k9sak.K9SakService
import no.nav.k9punsj.journalpost.JournalpostService
import no.nav.k9punsj.tilgangskontroll.abac.IPepClient
import no.nav.k9punsj.tilgangskontroll.azuregraph.IAzureGraphService
import no.nav.k9punsj.util.LesFraFilUtil
import no.nav.k9punsj.utils.objectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.web.ErrorResponseException
import org.springframework.web.reactive.function.server.ServerRequest

internal class PleiepengerSyktBarnAuthorizationUnitTest {

    private val jsonMapper = objectMapper()
    private val personService = mockk<PersonService>()
    private val mappeService = mockk<MappeService>()
    private val journalpostService = mockk<JournalpostService>()
    private val azureGraphService = mockk<IAzureGraphService>()
    private val soknadService = mockk<SoknadService>()
    private val k9SakService = mockk<K9SakService>()
    private val aksjonspunktService = mockk<AksjonspunktService>()
    private val pepClient = mockk<IPepClient>()
    private val service = PleiepengerSyktBarnService(
        personService = personService,
        mappeService = mappeService,
        journalpostService = journalpostService,
        azureGraphService = azureGraphService,
        objectMapper = jsonMapper,
        soknadService = soknadService,
        k9SakService = k9SakService,
        aksjonspunktService = aksjonspunktService,
        pepClient = pepClient
    )

    private val fixtureBarn = "22222222222"
    private val identerMedBarn = listOf("02030050163", fixtureBarn)
    private val søknadId = "8eb74ae9-9b41-4fc6-839b-7ecb04a94b73"
    private val søker = Person(personId = "stored-person-id", norskIdent = "02030050163", aktørId = "actor-id")
    private val søknadEntitet = SøknadEntitet(
        søknadId = søknadId,
        bunkeId = "bundle-id",
        søkerId = søker.personId,
        journalposter = mutableMapOf("journalposter" to listOf("987654321"))
    )
    private val søknad = PleiepengerSyktBarnSøknadDto(
        soeknadId = søknadId,
        soekerId = "02020050134",
        harInfoSomIkkeKanPunsjes = false,
        harMedisinskeOpplysninger = false
    )

    @Test
    fun `Avvist oppdatering starter verken lagring eller journalpostoppdatering`(): Unit = runBlocking {
        coEvery { soknadService.hentSøknad(søknadId) } returns søknadEntitet
        coEvery { personService.finnPerson(søknadEntitet.søkerId) } returns søker
        coEvery {
            pepClient.harSendeInnTilgang(søker.norskIdent, PleiepengerSyktBarnRoutes.Urls.OppdaterEksisterendeSøknad)
        } returns false

        val response = service.oppdaterEksisterendeSøknad(mockk<ServerRequest>(relaxed = true), søknad)

        assertThat(response.statusCode()).isEqualTo(HttpStatus.FORBIDDEN)
        coVerify(exactly = 0) {
            mappeService.utfyllendeInnsendingPsb(søknadEntitet, søknad, any())
        }
        coVerify(exactly = 0) {
            journalpostService.settKildeHvisIkkeFinnesFraFør(any(), any())
        }
        coVerify(exactly = 0) { azureGraphService.hentIdentTilInnloggetBruker() }
    }

    @Test
    fun `Avvist validering starter verken validering eller lagring`(): Unit = runBlocking {
        coEvery { soknadService.hentSøknad(søknadId) } returns søknadEntitet
        coEvery { personService.finnPerson(søknadEntitet.søkerId) } returns søker
        coEvery {
            pepClient.harSendeInnTilgang(søker.norskIdent, PleiepengerSyktBarnRoutes.Urls.ValiderSøknad)
        } returns false

        val response = service.validerSøknad(søknad)

        assertThat(response.statusCode()).isEqualTo(HttpStatus.FORBIDDEN)
        coVerify(exactly = 0) {
            k9SakService.hentPerioderSomFinnesIK9ForSaksnummer(any())
        }
        coVerify(exactly = 0) {
            mappeService.utfyllendeInnsendingPsb(søknadEntitet, søknad, any())
        }
        coVerify(exactly = 0) { azureGraphService.hentIdentTilInnloggetBruker() }
    }

    @Test
    fun `Godkjent oppdatering erstatter innsenders identitet med lagret søker før lagring`(): Unit = runBlocking {
        val dtoFraFixture = dtoMedSøker("02020050134")
        val dtoMedLagretSøker = dtoFraFixture.copy(soekerId = søker.norskIdent)
        coEvery { soknadService.hentSøknad(søknadId) } returns søknadEntitet
        coEvery { personService.finnPerson(søknadEntitet.søkerId) } returns søker
        coEvery {
            pepClient.harSendeInnTilgang(identerMedBarn, identerMedBarn, PleiepengerSyktBarnRoutes.Urls.OppdaterEksisterendeSøknad)
        } returns true
        coEvery { azureGraphService.hentIdentTilInnloggetBruker() } returns "caseworker"
        coEvery {
            mappeService.utfyllendeInnsendingPsb(
                søknadEntitet,
                match { it.soekerId == søker.norskIdent },
                "caseworker"
            )
        } returns Pair(søknadEntitet, dtoMedLagretSøker)
        coEvery { journalpostService.settKildeHvisIkkeFinnesFraFør(any(), søker.aktørId) } returns Unit

        val response = service.oppdaterEksisterendeSøknad(mockk<ServerRequest>(relaxed = true), dtoFraFixture)

        assertThat(response.statusCode()).isEqualTo(HttpStatus.OK)
        coVerify(exactly = 1) {
            pepClient.harSendeInnTilgang(identerMedBarn, identerMedBarn, PleiepengerSyktBarnRoutes.Urls.OppdaterEksisterendeSøknad)
        }
        coVerify(exactly = 1) {
            mappeService.utfyllendeInnsendingPsb(
                søknadEntitet,
                match { it.soekerId == søker.norskIdent },
                "caseworker"
            )
        }
    }

    @Test
    fun `Godkjent validering mapper og lagrer med identiteten til lagret søker`(): Unit = runBlocking {
        val dtoFraFixture = dtoMedSøker("02020050134")
        val dtoMedLagretSøker = dtoFraFixture.copy(soekerId = søker.norskIdent)
        coEvery { soknadService.hentSøknad(søknadId) } returns søknadEntitet
        coEvery { personService.finnPerson(søknadEntitet.søkerId) } returns søker
        coEvery {
            pepClient.harSendeInnTilgang(identerMedBarn, identerMedBarn, PleiepengerSyktBarnRoutes.Urls.ValiderSøknad)
        } returns true
        coEvery { azureGraphService.hentIdentTilInnloggetBruker() } returns "caseworker"
        coEvery {
            mappeService.utfyllendeInnsendingPsb(
                søknadEntitet,
                match { it.soekerId == søker.norskIdent },
                "caseworker"
            )
        } returns Pair(søknadEntitet, dtoMedLagretSøker)

        val response = service.validerSøknad(dtoFraFixture)

        assertThat(response.statusCode()).isEqualTo(HttpStatus.ACCEPTED)
        coVerify(exactly = 1) {
            pepClient.harSendeInnTilgang(identerMedBarn, identerMedBarn, PleiepengerSyktBarnRoutes.Urls.ValiderSøknad)
        }
        coVerify(exactly = 1) {
            mappeService.utfyllendeInnsendingPsb(
                søknadEntitet,
                match { it.soekerId == søker.norskIdent },
                "caseworker"
            )
        }
    }

    @Test
    fun `Concurrent draft change returns conflict rather than validation success`() {
        val dtoFraFixture = dtoMedSøker(søker.norskIdent)
        coEvery { soknadService.hentSøknad(søknadId) } returns søknadEntitet
        coEvery { personService.finnPerson(søknadEntitet.søkerId) } returns søker
        coEvery {
            pepClient.harSendeInnTilgang(identerMedBarn, identerMedBarn, PleiepengerSyktBarnRoutes.Urls.ValiderSøknad)
        } returns true
        coEvery { azureGraphService.hentIdentTilInnloggetBruker() } returns "caseworker"
        coEvery {
            mappeService.utfyllendeInnsendingPsb(søknadEntitet, any(), "caseworker")
        } throws PsbUtkastEndretException()

        val error = Assertions.assertThrows(ErrorResponseException::class.java) {
            runBlocking { service.validerSøknad(dtoFraFixture) }
        }

        assertThat(error.statusCode).isEqualTo(HttpStatus.CONFLICT)
    }

    private fun dtoMedSøker(soekerId: String): PleiepengerSyktBarnSøknadDto =
        jsonMapper.convertValue<PleiepengerSyktBarnSøknadDto>(
            LesFraFilUtil.søknadFraFrontend().apply {
                put("soeknadId", søknadId)
                put("soekerId", soekerId)
                put("journalposter", arrayOf("987654321"))
            }
        )
}
