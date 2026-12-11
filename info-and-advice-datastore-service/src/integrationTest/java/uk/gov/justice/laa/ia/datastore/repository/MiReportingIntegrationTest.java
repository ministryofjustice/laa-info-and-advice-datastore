package uk.gov.justice.laa.ia.datastore.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import lombok.experimental.ExtensionMethod;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import uk.gov.justice.laa.ia.datastore.entity.ApplicationEntity;
import uk.gov.justice.laa.ia.datastore.generator.ApplicationEntityBuilderExtensions;
import uk.gov.justice.laa.ia.datastore.generator.ApplicationEntityGenerator;
import uk.gov.justice.laa.ia.datastore.generator.ClientDetailsEntityGenerator;
import uk.gov.justice.laa.ia.datastore.generator.DeclarationEntityGenerator;
import uk.gov.justice.laa.ia.datastore.utils.BaseIntegrationTest;

@ExtensionMethod(ApplicationEntityBuilderExtensions.class)
class MiReportingIntegrationTest extends BaseIntegrationTest {
  @Autowired private JdbcTemplate jdbcTemplate;

  @Test
  void reportingReaderCanJoinApplicationsToDeclarationsWithoutPublicTableAccess() {
    ApplicationEntity withDeclaration =
        applicationRepository.saveAndFlush(
            ApplicationEntityGenerator.createWithoutId(builder -> {
              builder.withDefaultClientDetails();
              builder.declaration(DeclarationEntityGenerator.createWithoutId(null));
            }));
    ApplicationEntity withoutDeclaration =
        applicationRepository.saveAndFlush(
            ApplicationEntityGenerator.createWithoutId(
                builder -> builder.withDefaultClientDetails()));

    jdbcTemplate.execute("SET LOCAL ROLE mi_reporting_reader");
    var rows =
        jdbcTemplate.queryForList(
            """
            SELECT a.id, a.declaration_id, a.created_at AS application_created_at,
                   d.created_at AS declaration_created_at
            FROM mi_reporting.applications a
            LEFT JOIN mi_reporting.declaration d ON d.id = a.declaration_id
            WHERE a.id IN (?, ?)
            """,
            withDeclaration.getId(),
            withoutDeclaration.getId());

    assertThat(rows).hasSize(2);
    var linked =
        rows.stream()
            .filter(row -> row.get("id").equals(withDeclaration.getId()))
            .findFirst()
            .orElseThrow();
    assertThat(linked.get("declaration_id")).isEqualTo(withDeclaration.getDeclaration().getId());
    assertThat(linked.get("application_created_at")).isNotNull();
    assertThat(linked.get("declaration_created_at")).isNotNull();
    var unlinked =
        rows.stream()
            .filter(row -> row.get("id").equals(withoutDeclaration.getId()))
            .findFirst()
            .orElseThrow();
    assertThat(unlinked.get("declaration_id")).isNull();
    assertThat(unlinked.get("declaration_created_at")).isNull();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT has_table_privilege('public.applications', 'SELECT')", Boolean.class))
        .isFalse();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT has_table_privilege('public.declaration', 'SELECT')", Boolean.class))
        .isFalse();
  }

  @Test
  void clientDetailsViewExposesNiNumberPresenceOnly() {
    ApplicationEntity withNi =
        applicationRepository.saveAndFlush(
            ApplicationEntityGenerator.createWithoutId(
                builder -> builder.withDefaultClientDetails()));
    ApplicationEntity withoutNi =
        applicationRepository.saveAndFlush(
            ApplicationEntityGenerator.createWithoutId(builder ->
                builder.clientDetails(
                    ClientDetailsEntityGenerator.createWithoutId(
                        clientBuilder -> clientBuilder.niNumber(null)))));

    jdbcTemplate.execute("SET LOCAL ROLE mi_reporting_reader");
    var rows =
        jdbcTemplate.queryForList(
            "SELECT * FROM mi_reporting.client_details WHERE id IN (?, ?)",
            withNi.getClientDetails().getId(),
            withoutNi.getClientDetails().getId());

    assertThat(rows).hasSize(2);
    assertThat(rows).allSatisfy(row -> assertThat(row).doesNotContainKey("ni_number"));
    assertThat(hasNiNumber(rows, withNi)).isTrue();
    assertThat(hasNiNumber(rows, withoutNi)).isFalse();
  }

  private static boolean hasNiNumber(
      List<Map<String, Object>> rows, ApplicationEntity application) {
    return rows.stream()
        .filter(row -> row.get("id").equals(application.getClientDetails().getId()))
        .findFirst()
        .orElseThrow()
        .get("has_ni_number")
        .equals(true);
  }
}
