package no.nav.k9punsj.tilgangskontroll

import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import no.nav.k9punsj.tilgangskontroll.abac.IPepClient

internal class SøknadPersonerTest {

    @Test
    fun `Blank eller manglende søker gir aldri liste kun med relaterte personer`() {
        listOf(null, "", "  ").forEach { søker ->
            assertThatThrownBy { SøknadPersoner.alle(søker, listOf("22222222222")) }
                .isInstanceOf(IllegalStateException::class.java)
            assertThatThrownBy { SøknadPersoner.alle(søker) }
                .isInstanceOf(IllegalStateException::class.java)
        }
    }

    @Test
    fun `Søker beholdes først og blanke eller manglende relaterte filtreres bort`() {
        val identer = SøknadPersoner.alle("01010050023", listOf(null, "", " ", "22222222222", "01010050023"))

        assertThat(identer).containsExactly("01010050023", "22222222222")
    }

    @Test
    fun `Utkast uten relaterte identer gir kun søker`() {
        val node = ObjectMapper().readTree("""{"barn":{"norskIdent":null,"foedselsdato":"2020-01-01"}}""")

        assertThat(SøknadPersoner.alle("01010050023", SøknadPersoner.identer(node, "barn")))
            .containsExactly("01010050023")
    }

    @Test
    fun `Opprettelse med blank søker nektes uten kall til PEP`(): Unit = runBlocking {
        val pep = mockk<IPepClient>()
        coEvery { pep.harSendeInnTilgang(any<String>(), any()) } returns true
        coEvery { pep.harSendeInnTilgang(any<List<String>>(), any(), any()) } returns true

        val svar = InnloggetUtils(pep).harInnloggetBrukerTilgangTilÅSendeInn(" ", listOf("22222222222"), "/url")

        assertThat(svar!!.statusCode().value()).isEqualTo(403)
        coVerify(exactly = 0) { pep.harSendeInnTilgang(any<String>(), any()) }
        coVerify(exactly = 0) { pep.harSendeInnTilgang(any<List<String>>(), any(), any()) }
    }
}
