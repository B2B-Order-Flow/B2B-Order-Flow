package com.b2borderflow.core.dictionary;

import static org.assertj.core.api.Assertions.assertThat;

import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.support.WeekTwoApiSupport;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Справочники недели 3 (docs/system/api-contract.md, 6.11): причины отклонения
 * с фильтром по шагу и всегда доступным OTHER, причины отмены по сторонам,
 * причины паузы с признаком автоматической.
 */
class DictionaryIntegrationTest extends WeekTwoApiSupport {

    @Test
    void rejectionReasonsAreFilteredByStageAndAlwaysContainOther() {
        String token = dictionaryUser();
        ApiResponse all = get("/internal/v1/dictionaries/rejection-reasons", token, Role.LAWYER);
        assertStatus(all, 200);
        assertThat(codes(all)).contains("OTHER", "TECH_NO_NETWORK", "LEGAL_TERMS_UNACCEPTABLE");

        ApiResponse tech = get("/internal/v1/dictionaries/rejection-reasons?stageType=TECH_CHECK",
                token, Role.LAWYER);
        assertStatus(tech, 200);
        assertThat(codes(tech)).contains("OTHER", "TECH_NO_NETWORK")
                .doesNotContain("LEGAL_TERMS_UNACCEPTABLE");
        assertThat(items(tech).stream()
                .filter(item -> "OTHER".equals(item.get("code")))
                .count()).isEqualTo(1);
    }

    @Test
    void cancelAndPauseReasonsExposeContractFields() {
        String token = dictionaryUser();
        ApiResponse cancel = get("/internal/v1/dictionaries/cancel-reasons", token, Role.LAWYER);
        assertStatus(cancel, 200);
        assertThat(items(cancel)).anySatisfy(item -> {
            assertThat(item.get("code")).isEqualTo("CLIENT_CHANGED_MIND");
            assertThat(item.get("party")).isEqualTo("CLIENT");
        });
        assertThat(items(cancel)).anySatisfy(item -> {
            assertThat(item.get("code")).isEqualTo("CONNECTION_IMPOSSIBLE");
            assertThat(item.get("party")).isEqualTo("OPERATOR");
        });

        ApiResponse pause = get("/internal/v1/dictionaries/pause-reasons", token, Role.LAWYER);
        assertStatus(pause, 200);
        assertThat(items(pause)).anySatisfy(item -> {
            assertThat(item.get("code")).isEqualTo("REWORK");
            assertThat(item.get("automatic")).isEqualTo(true);
        });
        assertThat(items(pause)).anySatisfy(item -> {
            assertThat(item.get("code")).isEqualTo("NO_ACCESS");
            assertThat(item.get("automatic")).isEqualTo(false);
        });

        ApiResponse contractTypes = get("/internal/v1/dictionaries/contract-types", token, Role.LAWYER);
        assertStatus(contractTypes, 200);
        assertThat(codes(contractTypes)).containsExactly("OFFER", "STANDARD", "CLIENT_FORM");
    }

    @Test
    void unknownDictionaryIsNotFound() {
        String token = dictionaryUser();
        ApiResponse unknown = get("/internal/v1/dictionaries/unknown", token, Role.LAWYER);
        assertStatus(unknown, 404);
        assertThat(unknown.body().get("code")).isEqualTo("NOT_FOUND");
    }

    private String dictionaryUser() {
        createUser("dict.lawyer", "Юрист", Role.LAWYER);
        return login("dict.lawyer");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(ApiResponse response) {
        return (List<Map<String, Object>>) response.body().get("items");
    }

    private static List<Object> codes(ApiResponse response) {
        return items(response).stream().map(item -> item.get("code")).toList();
    }
}
