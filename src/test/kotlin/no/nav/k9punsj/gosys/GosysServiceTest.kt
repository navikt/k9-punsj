package no.nav.k9punsj.gosys

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import no.nav.k9punsj.akjonspunkter.AksjonspunktService
import no.nav.k9punsj.integrasjoner.dokarkiv.SafDtos
import no.nav.k9punsj.integrasjoner.gosys.GosysRoutes
import no.nav.k9punsj.integrasjoner.gosys.GosysService
import no.nav.k9punsj.integrasjoner.gosys.OppgaveGateway
import no.nav.k9punsj.integrasjoner.pdl.IdentPdl
import no.nav.k9punsj.integrasjoner.pdl.PdlResponse
import no.nav.k9punsj.integrasjoner.pdl.PdlService
import no.nav.k9punsj.journalpost.JournalpostService
import no.nav.k9punsj.journalpost.dto.JournalpostInfo
import no.nav.k9punsj.tilgangskontroll.azuregraph.IAzureGraphService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import java.time.LocalDateTime

internal class GosysServiceTest {
    private val pdlService = mockk<PdlService>()
    private val journalpostService = mockk<JournalpostService>()
    private val oppgaveGateway = mockk<OppgaveGateway>()
    private val aksjonspunktService = mockk<AksjonspunktService>(relaxed = true)
    private val azureGraphService = mockk<IAzureGraphService>()

    private val gosysService = GosysService(
        pdlService = pdlService,
        journalpostService = journalpostService,
        oppgaveGateway = oppgaveGateway,
        aksjonspunktService = aksjonspunktService,
        azureGraphService = azureGraphService
    )

    private val journalpostId = "123"
    private val valgtIdent = "11111111111"
    private val valgtAktørId = "1000000000001"
    private val journalpostIdent = "22222222222"

    init {
        coEvery { pdlService.identifikator(valgtIdent) } returns pdlResponse(valgtAktørId)
        coEvery { oppgaveGateway.opprettOppgave(any(), any(), any()) } returns (HttpStatus.OK to null)
        coEvery { azureGraphService.hentIdentTilInnloggetBruker() } returns "Z000000"
        coEvery { journalpostService.settTilFerdig(any(), any(), any(), any(), any()) } returns (HttpStatus.OK to null)
    }

    @Test
    fun `avvikende person uten bekreftelse gir conflict og oppretter ikke oppgave`(): Unit = runBlocking {
        mockJournalpost(bruker = SafDtos.Bruker(id = journalpostIdent, type = SafDtos.BrukerType.FNR.name))
        coEvery { pdlService.aktørIdFor(journalpostIdent) } returns "1000000000002"

        val response = gosysService.opprettJournalforingsOppgave(request(bekreftetAvvikendePerson = false))

        assertThat(response.statusCode().value()).isEqualTo(HttpStatus.CONFLICT.value())
        coVerify(exactly = 0) { oppgaveGateway.opprettOppgave(any(), any(), any()) }
    }

    @Test
    fun `avvikende person med bekreftelse oppretter oppgave på valgt person`(): Unit = runBlocking {
        mockJournalpost(bruker = SafDtos.Bruker(id = journalpostIdent, type = SafDtos.BrukerType.FNR.name))
        coEvery { pdlService.aktørIdFor(journalpostIdent) } returns "1000000000002"

        val response = gosysService.opprettJournalforingsOppgave(request(bekreftetAvvikendePerson = true))

        assertThat(response.statusCode().value()).isEqualTo(HttpStatus.OK.value())
        coVerify(exactly = 1) { oppgaveGateway.opprettOppgave(valgtAktørId, journalpostId, any()) }
    }

    @Test
    fun `samme person med annen ident krever ikke bekreftelse`(): Unit = runBlocking {
        mockJournalpost(bruker = SafDtos.Bruker(id = journalpostIdent, type = SafDtos.BrukerType.FNR.name))
        coEvery { pdlService.aktørIdFor(journalpostIdent) } returns valgtAktørId

        val response = gosysService.opprettJournalforingsOppgave(request(bekreftetAvvikendePerson = false))

        assertThat(response.statusCode().value()).isEqualTo(HttpStatus.OK.value())
        coVerify(exactly = 1) { oppgaveGateway.opprettOppgave(valgtAktørId, journalpostId, any()) }
    }

    @Test
    fun `journalpost uten bruker krever ikke bekreftelse`(): Unit = runBlocking {
        mockJournalpost(bruker = null)

        val response = gosysService.opprettJournalforingsOppgave(request(bekreftetAvvikendePerson = false))

        assertThat(response.statusCode().value()).isEqualTo(HttpStatus.OK.value())
        coVerify(exactly = 0) { pdlService.aktørIdFor(any()) }
        coVerify(exactly = 1) { oppgaveGateway.opprettOppgave(valgtAktørId, journalpostId, any()) }
    }

    @Test
    fun `journalpost uten bruker men med avvikende avsender krever ikke bekreftelse`(): Unit = runBlocking {
        mockJournalpost(
            bruker = null,
            avsenderMottaker = SafDtos.AvsenderMottaker(
                id = journalpostIdent,
                type = SafDtos.AvsenderMottakertype.FNR.name,
                navn = null
            )
        )

        val response = gosysService.opprettJournalforingsOppgave(request(bekreftetAvvikendePerson = false))

        assertThat(response.statusCode().value()).isEqualTo(HttpStatus.OK.value())
        coVerify(exactly = 0) { pdlService.aktørIdFor(any()) }
        coVerify(exactly = 1) { oppgaveGateway.opprettOppgave(valgtAktørId, journalpostId, any()) }
    }

    @Test
    fun `avvikende bruker med aktørId uten bekreftelse gir conflict`(): Unit = runBlocking {
        mockJournalpost(bruker = SafDtos.Bruker(id = "1000000000002", type = SafDtos.BrukerType.AKTOERID.name))

        val response = gosysService.opprettJournalforingsOppgave(request(bekreftetAvvikendePerson = false))

        assertThat(response.statusCode().value()).isEqualTo(HttpStatus.CONFLICT.value())
        coVerify(exactly = 0) { oppgaveGateway.opprettOppgave(any(), any(), any()) }
    }

    @Test
    fun `journalpost som ikke finnes ved oppslag av bruker gir not found og oppretter ikke oppgave`(): Unit = runBlocking {
        mockJournalpost(bruker = null)
        coEvery { journalpostService.hentSafJournalPost(journalpostId) } returns null

        val response = gosysService.opprettJournalforingsOppgave(request(bekreftetAvvikendePerson = false))

        assertThat(response.statusCode().value()).isEqualTo(HttpStatus.NOT_FOUND.value())
        coVerify(exactly = 0) { oppgaveGateway.opprettOppgave(any(), any(), any()) }
    }

    private fun mockJournalpost(
        bruker: SafDtos.Bruker?,
        avsenderMottaker: SafDtos.AvsenderMottaker? = null
    ) {
        val (norskIdent, aktørId) = when {
            bruker?.type == SafDtos.BrukerType.FNR.name -> bruker?.id to null
            bruker?.type == SafDtos.BrukerType.AKTOERID.name -> null to bruker?.id
            avsenderMottaker?.type == SafDtos.AvsenderMottakertype.FNR.name -> avsenderMottaker?.id to null
            else -> null to null
        }
        coEvery { journalpostService.hentJournalpostInfo(journalpostId) } returns journalpostInfo(norskIdent, aktørId)
        coEvery { journalpostService.hentSafJournalPost(journalpostId) } returns SafDtos.Journalpost(
            journalpostId = journalpostId,
            tema = null,
            tittel = null,
            journalposttype = SafDtos.JournalpostType.INNGAAENDE.kode,
            journalstatus = SafDtos.Journalstatus.MOTTATT.name,
            bruker = bruker,
            sak = null,
            avsender = null,
            avsenderMottaker = avsenderMottaker,
            dokumenter = emptyList(),
            relevanteDatoer = emptyList(),
            datoOpprettet = LocalDateTime.now()
        )
    }

    private fun request(bekreftetAvvikendePerson: Boolean) = GosysRoutes.GosysOpprettJournalføringsOppgaveRequest(
        norskIdent = valgtIdent,
        journalpostId = journalpostId,
        bekreftetAvvikendePerson = bekreftetAvvikendePerson
    )

    private fun journalpostInfo(norskIdent: String?, aktørId: String?) = JournalpostInfo(
        journalpostId = journalpostId,
        norskIdent = norskIdent,
        aktørId = aktørId,
        dokumenter = emptyList(),
        mottattDato = LocalDateTime.now(),
        erInngående = true,
        journalpostStatus = SafDtos.Journalstatus.MOTTATT.name,
        journalpostType = SafDtos.JournalpostType.INNGAAENDE.kode
    )

    private fun pdlResponse(aktørId: String) = PdlResponse(
        ikkeTilgang = false,
        identPdl = IdentPdl(
            data = IdentPdl.Data(
                hentIdenter = IdentPdl.Data.HentIdenter(
                    identer = listOf(IdentPdl.Data.HentIdenter.Identer(gruppe = "AKTORID", historisk = false, ident = aktørId))
                )
            ),
            errors = null
        )
    )
}
