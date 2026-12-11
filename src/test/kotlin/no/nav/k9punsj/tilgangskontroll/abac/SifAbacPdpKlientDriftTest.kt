package no.nav.k9punsj.tilgangskontroll.abac

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import no.nav.helse.dusseldorf.oauth2.client.AccessTokenClient
import no.nav.helse.dusseldorf.oauth2.client.AccessTokenResponse
import no.nav.k9punsj.CALL_ID_KEY
import no.nav.k9punsj.CORRELATION_ID_KEY
import no.nav.k9punsj.REQUEST_ID_KEY
import no.nav.k9punsj.RequestContext
import no.nav.k9punsj.felles.RestKallException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders
import org.springframework.mock.web.reactive.function.server.MockServerRequest
import java.net.URI
import java.util.Base64
import kotlin.coroutines.EmptyCoroutineContext

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class SifAbacPdpKlientDriftTest {
    private val wireMock = WireMockServer(options().dynamicPort())
    private val operasjonPath = "/tilgangskontroll/v2/k9/operasjon"

    private val accessTokenClient = mockk<AccessTokenClient> {
        every { getOnBehalfOfAccessToken(any(), any()) } returns AccessTokenResponse("obo-token", 3600, "Bearer")
    }

    private lateinit var klient: SifAbacPdpKlient

    @BeforeAll
    fun start() {
        wireMock.start()
        klient = SifAbacPdpKlient(
            accessTokenClient = accessTokenClient,
            baseUrl = URI("${wireMock.baseUrl()}/tilgangskontroll/v2/k9"),
            scopes = setOf("sif-abac-pdp/.default"),
        )
    }

    @AfterAll
    fun stop() = wireMock.stop()

    @BeforeEach
    fun reset() = wireMock.resetAll()

    private fun stubOperasjon(status: Int, body: String) {
        wireMock.stubFor(
            post(urlEqualTo(operasjonPath)).willReturn(
                aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)
            )
        )
    }

    private fun <T> medInnloggetBruker(block: suspend () -> T): T {
        val enc = { s: String -> Base64.getEncoder().encodeToString(s.toByteArray()).replace("=", "") }
        val body = """{"aud":"a","iss":"i","iat":1,"nbf":1,"exp":2,"azp":"a","groups":[],"name":"Test","oid":"o","scp":"s","sub":"s","NAVident":"Z000000"}"""
        val request = MockServerRequest.builder()
            .header(HttpHeaders.AUTHORIZATION, "Bearer ${enc("h")}.${enc(body)}.sig")
            .attribute(REQUEST_ID_KEY, "req")
            .attribute(CORRELATION_ID_KEY, "corr")
            .attribute(CALL_ID_KEY, "call")
            .build()
        return runBlocking { RequestContext(EmptyCoroutineContext, request) { block() } }
    }

    @Test
    fun `sender DRIFT-operasjon med OBO-token og gir tilgang når PDP godkjenner`() {
        stubOperasjon(200, """{"harTilgang":true,"årsakerForIkkeTilgang":[]}""")

        val beslutning = medInnloggetBruker { klient.sjekkTilgangTilDrift() }

        assertThat(beslutning.harTilgang()).isTrue()
        wireMock.verify(
            postRequestedFor(urlEqualTo(operasjonPath))
                .withHeader(HttpHeaders.AUTHORIZATION, equalTo("Bearer obo-token"))
                .withRequestBody(equalToJson("""{"resource":"DRIFT","action":"UPDATE","aksjonspunktTyper":[]}"""))
        )
    }

    @Test
    fun `gir ikke tilgang når PDP nekter`() {
        stubOperasjon(200, """{"harTilgang":false,"årsakerForIkkeTilgang":[]}""")

        val beslutning = medInnloggetBruker { klient.sjekkTilgangTilDrift() }

        assertThat(beslutning.harTilgang()).isFalse()
    }

    @Test
    fun `kaster når PDP feiler`() {
        stubOperasjon(500, """{"feil":"nede"}""")

        assertThrows<RestKallException> {
            medInnloggetBruker { klient.sjekkTilgangTilDrift() }
        }
    }
}
