package no.nav.k9punsj.abac

import no.nav.k9.sak.typer.Saksnummer
import no.nav.k9punsj.LokalProfil
import no.nav.k9punsj.tilgangskontroll.abac.IPepClient
import no.nav.sif.abac.kontrakt.abac.resultat.Tilgangsbeslutning
import no.nav.sif.abac.kontrakt.abac.resultat.TilgangsbeslutningOgHistoriskSak
import no.nav.sif.abac.kontrakt.abac.resultat.TilgangsbeslutningOgSporingshint
import no.nav.sif.abac.kontrakt.person.AktørId
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import kotlin.collections.emptyMap

@Component
@LokalProfil
@Profile("test") // TODO Fjern denne når vi har fått ordnet opp i MockkBean for IPepClient.
internal class AlltidTilgangPepClient : IPepClient {
    override suspend fun harLesetilgang(fnr: List<String>, fnrForSporingslogg: List<String>, urlKallet: String) = true
    override suspend fun harLesetilgang(fnr: String, urlKallet: String) = true
    override suspend fun harLesetilgangTilSaksnummer(saksnummer: Saksnummer, urlKallet: String) = TilgangsbeslutningOgSporingshint(Tilgangsbeslutning(true, emptySet()), emptySet())
    override suspend fun harSkrivetilgangTilSaksnummer(saksnummer: Saksnummer, urlKallet: String): TilgangsbeslutningOgSporingshint = TilgangsbeslutningOgSporingshint(Tilgangsbeslutning(true, emptySet()), emptySet())
    override suspend fun harLesetilgangTilSaksnummerUtenAuditlogg(saksnummer: Saksnummer): TilgangsbeslutningOgSporingshint = TilgangsbeslutningOgSporingshint(Tilgangsbeslutning(true, emptySet()), emptySet())
    override suspend fun sjekkTilgangTilBrukersSakerOgGiInformasjonOmHistoriskSak(brukerAktørId: AktørId, urlKallet: String): TilgangsbeslutningOgHistoriskSak = TilgangsbeslutningOgHistoriskSak(Tilgangsbeslutning(true, emptySet()), emptyMap())
    override suspend fun harSendeInnTilgang(fnr: String, urlKallet: String) = true
    override suspend fun harSendeInnTilgang(fnr: List<String>, fnrForSporingslogg: List<String>, urlKallet: String) = true
    override suspend fun erSaksbehandler() = true
    override suspend fun harDriftTilgang() = true
}
