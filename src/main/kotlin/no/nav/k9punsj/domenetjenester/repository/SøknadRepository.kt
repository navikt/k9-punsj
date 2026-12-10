package no.nav.k9punsj.domenetjenester.repository

import com.fasterxml.jackson.module.kotlin.readValue
import kotliquery.Row
import kotliquery.queryOf
import kotliquery.sessionOf
import kotliquery.using
import no.nav.k9punsj.felles.dto.SøknadEntitet
import no.nav.k9punsj.utils.objectMapper
import org.springframework.stereotype.Repository
import java.util.UUID
import javax.sql.DataSource

@Repository
class SøknadRepository(private val dataSource: DataSource) {

    companion object {
        const val SØKNAD_TABLE = "soknad"
    }

    suspend fun opprettSøknad(søknad: SøknadEntitet): SøknadEntitet {
        return using(sessionOf(dataSource)) {
            return@using it.transaction { tx ->
                //language=PostgreSQL
                tx.run(
                    queryOf(
                        """
                    insert into $SØKNAD_TABLE as k (soknad_id, id_bunke, id_person, id_person_barn, barn_fodselsdato, soknad, journalposter, k9saksnummer)
                    values (:soknad_id, :id_bunke, :id_person, :id_person_barn, :barn_fodselsdato, :soknad :: jsonb, :journalposter :: jsonb, :k9saksnummer)
                    """,
                        mapOf(
                            "soknad_id" to UUID.fromString(søknad.søknadId),
                            "id_bunke" to UUID.fromString(søknad.bunkeId),
                            "id_person" to UUID.fromString(søknad.søkerId),
                            "id_person_barn" to if (søknad.barnId != null) UUID.fromString(søknad.barnId) else null,
                            "barn_fodselsdato" to søknad.barnFødselsdato,
                            "soknad" to objectMapper().writeValueAsString(søknad.søknad),
                            "journalposter" to objectMapper().writeValueAsString(søknad.journalposter),
                            "k9saksnummer" to søknad.k9saksnummer
                        )
                    ).asUpdate
                )
                return@transaction søknad
            }
        }
    }

    fun hentAlleSøknaderForBunke(bunkerId: String): List<SøknadEntitet> {
        return using(sessionOf(dataSource)) {
            it.transaction { tx ->
                tx.run(
                    queryOf(
                        "SELECT soknad_id, id_bunke, id_person, id_person_barn, barn_fodselsdato, soknad, journalposter, sendt_inn, endret_av, k9saksnummer FROM $SØKNAD_TABLE WHERE id_bunke = :id_bunke",
                        mapOf("id_bunke" to UUID.fromString(bunkerId))
                    )
                        .map { row ->
                            søknadEntitet(row)
                        }.asList
                )
            }
        }
    }

    fun oppdaterSøknad(søknad: SøknadEntitet) {
        return using(sessionOf(dataSource)) {
            return@using it.transaction { tx ->
                tx.run(
                    queryOf(
                        """
                    update $SØKNAD_TABLE
                    set soknad = :soknad :: jsonb,
                    journalposter = :journalposter :: jsonb,
                    endret_tid = now(),
                    endret_av = :endret_av
                    where soknad_id = :soknad_id
                    """,
                        mapOf(
                            "soknad_id" to UUID.fromString(søknad.søknadId),
                            "soknad" to objectMapper().writeValueAsString(søknad.søknad),
                            "journalposter" to objectMapper().writeValueAsString(søknad.journalposter),
                            "endret_av" to objectMapper().writeValueAsString(søknad.endret_av)
                        )
                    ).asUpdate
                )
            }
        }
    }

    suspend fun oppdaterPsbUtkast(
        forventetSøknad: SøknadEntitet,
        oppdatertSøknad: SøknadEntitet
    ): Boolean {
        return using(sessionOf(dataSource)) {
            it.transaction { tx ->
                tx.run(
                    queryOf(
                        """
                    update $SØKNAD_TABLE
                    set soknad = :soknad :: jsonb,
                    journalposter = :journalposter :: jsonb,
                    endret_tid = now(),
                    endret_av = :endret_av
                    where soknad_id = :soknad_id
                    and sendt_inn = false
                    and soknad is not distinct from :forventet_soknad :: jsonb
                    and journalposter is not distinct from :forventet_journalposter :: jsonb
                    """,
                        mapOf(
                            "soknad_id" to UUID.fromString(oppdatertSøknad.søknadId),
                            "soknad" to objectMapper().writeValueAsString(oppdatertSøknad.søknad),
                            "journalposter" to objectMapper().writeValueAsString(oppdatertSøknad.journalposter),
                            "endret_av" to objectMapper().writeValueAsString(oppdatertSøknad.endret_av),
                            "forventet_soknad" to objectMapper().writeValueAsString(forventetSøknad.søknad),
                            "forventet_journalposter" to objectMapper().writeValueAsString(forventetSøknad.journalposter)
                        )
                    ).asUpdate
                ) > 0
            }
        }
    }

    suspend fun hentSøknad(søknadId: String): SøknadEntitet? {
        return using(sessionOf(dataSource)) {
            it.transaction { tx ->
                tx.run(
                    queryOf(
                        "SELECT soknad_id, id_bunke, id_person, id_person_barn, barn_fodselsdato, soknad, journalposter, sendt_inn, endret_av, k9saksnummer FROM $SØKNAD_TABLE WHERE soknad_id = :soknad_id",
                        mapOf("soknad_id" to UUID.fromString(søknadId))
                    )
                        .map { row ->
                            søknadEntitet(row)
                        }.asSingle
                )
            }
        }
    }

    private fun søknadEntitet(row: Row) = SøknadEntitet(
        søknadId = row.string("soknad_id"),
        bunkeId = row.string("id_bunke"),
        søkerId = row.string("id_person"),
        barnId = row.stringOrNull("id_person_barn"),
        barnFødselsdato = row.localDateOrNull("barn_fodselsdato"),
        søknad = objectMapper().readValue(row.string("soknad")),
        journalposter = objectMapper().readValue(row.string("journalposter")),
        sendtInn = row.boolean("sendt_inn"),
        endret_av = row.stringOrNull("endret_av"),
        k9saksnummer = row.stringOrNull("k9saksnummer")
    )

    suspend fun markerSomSendtInn(søknadId: String) {
        return using(sessionOf(dataSource)) {
            return@using it.transaction { tx ->
                tx.run(
                    queryOf(
                        """
                    update $SØKNAD_TABLE
                    set SENDT_INN = true,
                    SENDT_INN_TIDSPUNKT = now()
                    where soknad_id = :soknad_id
                    """,
                        mapOf(
                            "soknad_id" to UUID.fromString(søknadId)
                        )
                    ).asUpdate
                )
            }
        }
    }
}
