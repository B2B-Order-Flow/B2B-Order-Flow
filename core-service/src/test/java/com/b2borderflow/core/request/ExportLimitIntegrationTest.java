package com.b2borderflow.core.request;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.company.Company;
import com.b2borderflow.core.company.CompanyStatus;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.support.AbstractIntegrationTest;
import com.b2borderflow.core.user.AppUser;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** Лимит строк CSV-выгрузки (archive-export.md, 6.2) на уменьшенном пределе. */
@TestPropertySource(properties = "app.exports.max-rows=1")
class ExportLimitIntegrationTest extends AbstractIntegrationTest {

    @Test
    void exportAboveConfiguredRowLimitIsRejected() {
        AppUser client = createUser("limit.client", "Клиент лимита");
        Company company = createCompany("ООО Лимит", "7725012343",
                CompanyStatus.ACTIVE, client);
        createUser("limit.coordinator", "Координатор лимита", Role.COORDINATOR);
        insertClosed(company.getId(), "REQ-2026-900401", client.getId());
        insertClosed(company.getId(), "REQ-2026-900402", client.getId());

        ApiResponse response = post("/internal/v1/exports/requests",
                login("limit.coordinator"), Role.COORDINATOR,
                Map.of("format", "CSV", "filters", Map.of()));

        assertStatus(response, 422);
        assertThat(response.body().get("code")).isEqualTo("EXPORT_TOO_LARGE");
        assertThat(jdbc.queryForObject("select count(*) from export_job",
                Integer.class)).isZero();
    }

    private static void assertStatus(ApiResponse response, int expected) {
        assertThat(response.status()).isEqualTo(expected);
    }

    private void insertClosed(UUID companyId, String number, UUID createdBy) {
        jdbc.update("""
                insert into request (id, number, company_id, created_by, status, status_changed_at,
                    integration_error, commitment_level, route_version, address, segment,
                    request_class, submitted_at, closed_at, created_at, updated_at,
                    accepted_by_default)
                values (?, ?, ?, ?, 'CLOSED', now(), false, 0, 1,
                    'Адрес лимита', 'SMB', 'LARGE',
                    timestamptz '2026-11-01 10:00:00+00',
                    timestamptz '2026-11-15 10:00:00+00',
                    timestamptz '2026-11-01 10:00:00+00',
                    timestamptz '2026-11-15 10:00:00+00', false)
                """, UUID.randomUUID(), number, companyId, createdBy);
    }
}
