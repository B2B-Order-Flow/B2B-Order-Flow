package com.b2borderflow.core.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * Проверки внутреннего контракта ядра без запуска Spring: состав операций недели 3
 * и защита служебных каналов. Контракт читается как ресурс из classpath.
 */
class CoreApiContractTest {

    /** Операции недели 3, которых не было в контракте 0.2.0. */
    private static final Map<String, String[]> WEEK_THREE_OPERATIONS = Map.ofEntries(
            Map.entry("/internal/v1/requests/{requestId}/data", new String[]{"patch"}),
            Map.entry("/internal/v1/requests/{requestId}/resubmit", new String[]{"post"}),
            Map.entry("/internal/v1/requests/{requestId}/revisions", new String[]{"get"}),
            Map.entry("/internal/v1/requests/{requestId}/route", new String[]{"get"}),
            Map.entry("/internal/v1/stages/{stageId}/decision", new String[]{"post"}),
            Map.entry("/internal/v1/stages/{stageId}/return", new String[]{"post"}),
            Map.entry("/internal/v1/stages/{stageId}/problem", new String[]{"post"}),
            Map.entry("/internal/v1/requests/{requestId}/contract/change-request", new String[]{"post"}),
            Map.entry("/internal/v1/requests/{requestId}/defect-claim", new String[]{"post"}),
            Map.entry("/internal/v1/requests/{requestId}/cancel", new String[]{"post"}),
            Map.entry("/internal/v1/requests/{requestId}/cancellation-requests", new String[]{"get", "post"}),
            Map.entry("/internal/v1/cancellation-requests/{cancellationId}/costs", new String[]{"post"}),
            Map.entry("/internal/v1/cancellation-requests/{cancellationId}/confirm-costs", new String[]{"post"}),
            Map.entry("/internal/v1/cancellation-requests/{cancellationId}/approve", new String[]{"post"}),
            Map.entry("/internal/v1/cancellation-requests/{cancellationId}/accept", new String[]{"post"}),
            Map.entry("/internal/v1/cancellation-requests/{cancellationId}/reject", new String[]{"post"}),
            Map.entry("/internal/v1/cancellation-requests/{cancellationId}/withdraw", new String[]{"post"}),
            Map.entry("/internal/v1/dictionaries/{name}", new String[]{"get"}));

    /** Операции П2: уже есть в шлюзе, добавляются в контракт ядра. */
    private static final Map<String, String[]> P2_OPERATIONS = Map.ofEntries(
            Map.entry("/internal/v1/requests/{requestId}/from-rejected", new String[]{"post", "FollowUp"}),
            Map.entry("/internal/v1/archive/requests", new String[]{"get", "Archive"}),
            Map.entry("/internal/v1/exports/requests", new String[]{"post", "Archive"}),
            Map.entry("/internal/v1/exports/{exportId}", new String[]{"get", "Archive"}),
            Map.entry("/internal/v1/exports/{exportId}/download", new String[]{"get", "Archive"}));

    private static final Map<String, String[]> COMPANY_MEMBER_OPERATIONS = Map.of(
            "/internal/v1/companies/{companyId}/members", new String[]{"get", "post"},
            "/internal/v1/companies/{companyId}/members/{userId}/roles", new String[]{"put"},
            "/internal/v1/companies/{companyId}/members/{userId}", new String[]{"delete"});

    private static final Map<String, String[]> INVITATION_OPERATIONS = Map.of(
            "/internal/v1/requests/{requestId}/invitations", new String[]{"get", "post"},
            "/internal/v1/invitations/{invitationId}", new String[]{"get"},
            "/internal/v1/invitations/{invitationId}/accept", new String[]{"post"},
            "/internal/v1/invitations/{invitationId}/reject", new String[]{"post"},
            "/internal/v1/invitations/{invitationId}/revoke", new String[]{"post"});

    private static final Set<String> EXISTING_API_TAGS = Set.of(
            "Auth", "Companies", "Admin", "Requests", "Workflow",
            "Stages", "Sla", "Notifications", "Events", "Users");

    private static final Set<String> WEEK_THREE_TAGS = Set.of(
            "Rework", "Approvals", "Execution", "Contract", "Cancellation", "Dictionaries");

    private static Map<String, Object> document;

    @BeforeAll
    static void loadContract() {
        try (InputStream input = CoreApiContractTest.class.getResourceAsStream("/openapi/core-api.yaml")) {
            assertNotNull(input, "core-api.yaml должен лежать в src/main/resources/openapi");
            document = asMap(new Yaml().load(input), "core-api.yaml");
        } catch (IOException ex) {
            throw new IllegalStateException("Не удалось прочитать core-api.yaml", ex);
        }
    }

    @Test
    void weekThreeOperationsAreDeclared() {
        Map<String, Object> paths = asMap(document.get("paths"), "paths");
        for (Map.Entry<String, String[]> entry : WEEK_THREE_OPERATIONS.entrySet()) {
            Map<String, Object> path = asMap(paths.get(entry.getKey()), entry.getKey());
            for (String method : entry.getValue()) {
                Map<String, Object> operation = asMap(path.get(method), entry.getKey() + " " + method);
                assertNotNull(operation.get("operationId"),
                        "У операции " + method.toUpperCase() + " " + entry.getKey() + " нет operationId");
            }
        }
    }

    @Test
    void p2OperationsAreDeclaredWithGatewayTags() {
        for (Map.Entry<String, String[]> entry : P2_OPERATIONS.entrySet()) {
            String method = entry.getValue()[0];
            String expectedTag = entry.getValue()[1];
            Map<String, Object> operation = operation(entry.getKey(), method);
            assertNotNull(operation.get("operationId"), "У операции " + method.toUpperCase()
                    + " " + entry.getKey() + " нет operationId");
            List<String> tags = asList(operation.get("tags"),
                    entry.getKey() + " " + method + ": tags");
            assertEquals(List.of(expectedTag), tags, "Операция " + method.toUpperCase() + " "
                    + entry.getKey() + " должна быть в теге " + expectedTag
                    + ": иначе она попадёт в существующий интерфейс и сломает контроллер");
        }
    }

    /**
     * Справочники — единственная операция недели 3 с query-параметром. Без проверки
     * параметра и схемы ответа контрактный тест не заметит, что, например, `stageType`
     * потерялся при правке YAML.
     */
    @Test
    void dictionaryEndpointExposesStageTypeAndResponseSchema() {
        Map<String, Object> stageType = parameter("/internal/v1/dictionaries/{name}", "get", "stageType");
        assertEquals("query", stageType.get("in"), "stageType должен быть query-параметром");
        assertEquals(Boolean.FALSE, stageType.get("required"), "stageType необязателен");
        assertEquals("#/components/schemas/StageType",
                asMap(stageType.get("schema"), "Dictionary.stageType.schema").get("$ref"),
                "stageType должен ссылаться на общий StageType");
        assertEquals("#/components/schemas/DictionaryView",
                responseSchemaRef("/internal/v1/dictionaries/{name}", "get", "200"),
                "Ответ справочника должен быть DictionaryView");

        Set<Object> stageTypes = new HashSet<>(asList(schema("StageType").get("enum"), "StageType.enum"));
        assertTrue(stageTypes.containsAll(Set.of(
                        "TECH_CHECK", "RECHECK_TECH", "LEGAL_APPROVAL",
                        "FINANCE_APPROVAL", "PROCUREMENT_APPROVAL", "MGMT_APPROVAL")),
                "StageType должен содержать шаги ТВ и все виды согласований: " + stageTypes);

        assertEquals(Set.of("pause-reasons", "cancel-reasons", "rejection-reasons",
                        "contract-types", "attachment-kinds"),
                new HashSet<>(asList(schema("DictionaryName").get("enum"), "DictionaryName.enum")),
                "DictionaryName ограничен известными справочниками");

        assertEquals(Set.of("name", "items"),
                new HashSet<>(asList(schema("DictionaryView").get("required"), "DictionaryView.required")));
        assertEquals(Set.of("code", "title"),
                new HashSet<>(asList(schema("DictionaryItem").get("required"), "DictionaryItem.required")),
                "У значения справочника обязательны code и title");

        Map<String, Object> items = asMap(properties("DictionaryView").get("items"), "DictionaryView.items");
        assertEquals("array", items.get("type"));
        assertEquals("#/components/schemas/DictionaryItem",
                asMap(items.get("items"), "DictionaryView.items.items").get("$ref"));
    }

    @Test
    void routeStageKeepsRequiredByRulesOptionalForClients() {
        List<Object> required = asList(schema("RouteStageView").get("required"), "RouteStageView.required");
        assertFalse(required.contains("requiredByRules"),
                "requiredByRules не отдаётся клиенту, поэтому не может быть обязательным");
        assertTrue(required.containsAll(Set.of("type", "wave")));
        Map<String, Object> property = asMap(properties("RouteStageView").get("requiredByRules"),
                "RouteStageView.requiredByRules");
        assertTrue(String.valueOf(property.get("description")).contains("не отдаётся клиенту"),
                "В описании requiredByRules должно быть указано, что клиенту поле не отдаётся");
    }

    @Test
    void stageSlaSummaryContainsConfirmedFields() {
        Map<String, Object> properties = properties("StageSlaSummary");
        assertTrue(properties.keySet().containsAll(Set.of("status", "dueAt", "remainingMinutes", "overdue")),
                "Сводка SLA должна содержать status, dueAt, remainingMinutes и overdue");
        Map<String, Object> remainingMinutes = asMap(properties.get("remainingMinutes"),
                "StageSlaSummary.remainingMinutes");
        assertTrue(String.valueOf(remainingMinutes.get("description")).contains("календар"),
                "Остаток считается по календарю конкретного таймера");
    }

    @Test
    void p2SchemasDefineRequestAndResponse() {
        assertEquals(Set.of("format"),
                new HashSet<>(asList(schema("ExportRequestPayload").get("required"),
                        "ExportRequestPayload.required")));
        assertEquals(Set.of("id", "format", "status", "createdAt"),
                new HashSet<>(asList(schema("ExportJobView").get("required"),
                        "ExportJobView.required")));
        assertEquals(Set.of("CSV", "PDF"),
                new HashSet<>(asList(schema("ExportFormat").get("enum"), "ExportFormat.enum")));
        assertEquals("#/components/schemas/RequestView",
                responseSchemaRef("/internal/v1/requests/{requestId}/from-rejected", "post", "201"),
                "Новая заявка на основе отклонённой возвращает RequestView");
    }

    /**
     * Шлюз валидирует тело своим DTO. Если здесь `breakdown` станет объектом или
     * строкой, BFF начнёт отклонять валидный запрос — тест должен ловить это первым.
     */
    @Test
    void cancellationCostsBreakdownIsArrayOfItems() {
        Map<String, Object> breakdown = asMap(properties("CancellationCostsPayload").get("breakdown"),
                "CancellationCostsPayload.breakdown");
        assertEquals("array", breakdown.get("type"), "breakdown должен быть массивом");
        assertEquals(1, ((Number) breakdown.get("minItems")).intValue(), "breakdown не может быть пустым");
        assertEquals("#/components/schemas/CancellationCostItem",
                asMap(breakdown.get("items"), "CancellationCostsPayload.breakdown.items").get("$ref"));

        assertEquals(Set.of("description", "amount"),
                new HashSet<>(asList(schema("CancellationCostItem").get("required"),
                        "CancellationCostItem.required")));
        assertMinLength("CancellationCostItem", "description");
        assertEquals("^[0-9]+\\.[0-9]{2}$",
                asMap(properties("CancellationCostItem").get("amount"),
                        "CancellationCostItem.amount").get("pattern"));
    }

    @Test
    void requiredTextFieldsRejectBlankStrings() {
        Map<String, List<String>> fields = Map.ofEntries(
                Map.entry("StageDecisionPayload", List.of("comment", "reasonCode")),
                Map.entry("StageReturnPayload", List.of("comment")),
                Map.entry("StageProblemPayload", List.of("comment")),
                Map.entry("ContractChangeRequestPayload", List.of("comment")),
                Map.entry("DefectClaimPayload", List.of("reason")),
                Map.entry("CancellationReasonPayload", List.of("reasonCode")),
                Map.entry("CancellationRejectPayload", List.of("comment")),
                Map.entry("CancellationCostItem", List.of("description")));
        for (Map.Entry<String, List<String>> entry : fields.entrySet()) {
            for (String field : entry.getValue()) {
                assertMinLength(entry.getKey(), field);
            }
        }
    }

    @Test
    void commandRequiredFieldsAreDeclared() {
        Map<String, Set<String>> required = Map.ofEntries(
                Map.entry("StageDecisionPayload", Set.of("decision", "version")),
                Map.entry("StageReturnPayload", Set.of("comment", "version")),
                Map.entry("StageProblemPayload", Set.of("problem", "comment", "version")),
                Map.entry("ContractChangeRequestPayload", Set.of("comment", "version")),
                Map.entry("DefectClaimPayload", Set.of("reason", "version")),
                Map.entry("CancellationCostsPayload", Set.of("amount", "breakdown", "version")),
                Map.entry("ConfirmCostsPayload", Set.of("confirmed", "version")),
                Map.entry("CancellationRejectPayload", Set.of("comment", "version")),
                Map.entry("UpdateRequestDataPayload", Set.of("version")));
        for (Map.Entry<String, Set<String>> entry : required.entrySet()) {
            assertEquals(entry.getValue(), required(entry.getKey()),
                    "Обязательные поля " + entry.getKey() + " не совпадают с контрактом");
        }
    }

    @Test
    void confirmCostsDocumentsConditionalComment() {
        String description = String.valueOf(schema("ConfirmCostsPayload").get("description"));
        assertTrue(description.contains("confirmed = false"),
                "Описание должно фиксировать условную обязательность comment");
        Map<String, Object> comment = asMap(properties("ConfirmCostsPayload").get("comment"),
                "ConfirmCostsPayload.comment");
        assertTrue(String.valueOf(comment.get("description")).contains("confirmed = false"));
        assertMinLength("ConfirmCostsPayload", "comment");
    }

    /**
     * Аналитика задаёт `status` и `segment` списками (archive-export.md, 4).
     * В контракте и в шлюзе они должны быть массивами, а не одиночными строками.
     */
    @Test
    void archiveFiltersFollowAnalyticsLists() {
        Map<String, Object> status = parameter("/internal/v1/archive/requests", "get", "status");
        Map<String, Object> statusSchema = asMap(status.get("schema"), "archive.status.schema");
        assertEquals("array", statusSchema.get("type"));
        assertEquals("#/components/schemas/RequestStatus",
                asMap(statusSchema.get("items"), "archive.status.items").get("$ref"));
        assertEquals("form", status.get("style"));
        assertEquals(Boolean.TRUE, status.get("explode"));

        Map<String, Object> segment = parameter("/internal/v1/archive/requests", "get", "segment");
        Map<String, Object> segmentSchema = asMap(segment.get("schema"), "archive.segment.schema");
        assertEquals("array", segmentSchema.get("type"));
        Map<String, Object> segmentItems = asMap(segmentSchema.get("items"), "archive.segment.items");
        assertEquals("string", segmentItems.get("type"));
        assertEquals(List.of("SMB", "LARGE", "STRATEGIC"),
                asList(segmentItems.get("enum"), "archive.segment.items.enum"),
                "Допустимые сегменты должны быть перечислением, а не только текстом");
        String segmentDescription = String.valueOf(segment.get("description"));
        assertTrue(segmentDescription.contains("SMB")
                        && segmentDescription.contains("LARGE")
                        && segmentDescription.contains("STRATEGIC"),
                "В описании segment должны быть перечислены допустимые сегменты");

        assertEquals("array", asMap(properties("ExportFilters").get("status"),
                "ExportFilters.status").get("type"));
        Map<String, Object> exportSegment = asMap(properties("ExportFilters").get("segment"),
                "ExportFilters.segment");
        assertEquals("array", exportSegment.get("type"));
        assertEquals(List.of("SMB", "LARGE", "STRATEGIC"),
                asList(asMap(exportSegment.get("items"), "ExportFilters.segment.items").get("enum"),
                        "ExportFilters.segment.items.enum"),
                "ExportFilters.segment должен повторять enum архива");
    }

    @Test
    void archiveDeclaresPageAndSize() {
        for (String name : List.of("page", "size")) {
            Map<String, Object> parameter = parameter("/internal/v1/archive/requests", "get", name);
            assertEquals("query", parameter.get("in"));
            assertEquals(Boolean.FALSE, parameter.get("required"));
            assertEquals("integer", asMap(parameter.get("schema"), "archive." + name + ".schema").get("type"));
        }
        Map<String, Object> size = asMap(parameter("/internal/v1/archive/requests", "get", "size").get("schema"),
                "archive.size.schema");
        assertEquals(100, ((Number) size.get("maximum")).intValue());
    }

    @Test
    void techResultDocumentsT06T07AndT15b() {
        Map<String, Object> operation = operation("/internal/v1/stages/{stageId}/tech-result", "post");
        String summary = String.valueOf(operation.get("summary"));
        assertTrue(summary.contains("T06"), "T06 должен быть в summary tech-result");
        assertTrue(summary.contains("T15b"), "T15b должен быть в summary tech-result");
        String description = String.valueOf(operation.get("description")).replaceAll("\\s+", " ");
        assertFalse(description.contains("409 ILLEGAL_TRANSITION"),
                "WITH_CONSTRUCTION теперь принимается, старой подсказки про 409 быть не должно");
        assertTrue(description.contains("WITH_CONSTRUCTION"));
        assertTrue(description.contains("CONSTRUCTION"), "Должен быть описан маршрут стройки");
        assertTrue(description.contains("T13"), "Этап CONSTRUCTION создаётся после заключения договора");
        assertTrue(description.contains("одном варианте"), "Сценарий одного варианта должен быть описан");
        assertFalse(description.contains("OFFER_SELECTION"),
                "Выбор из нескольких вариантов относится к П2, не к контракту недели 3");
        assertTrue(description.contains("RECHECK_TECH"), "Должен быть описан этап повторной ТВ");
        assertTrue(description.contains("IN_EXECUTION"), "T15b без изменений возвращает в IN_EXECUTION");
        assertTrue(description.contains("пересобирается"), "T15b с изменениями пересобирает маршрут");
        assertTrue(description.contains("T20"), "При NONE отмена идёт по T20");
        assertTrue(description.contains("Уровень обязательств"),
                "T15b сохраняет уровень обязательств");
    }

    @Test
    void dictionaryDescriptionPointsToRejectionRules() {
        String description = String.valueOf(operation("/internal/v1/dictionaries/{name}", "get")
                .get("description"));
        assertTrue(description.contains("10.2"), "Ссылка на причины отклонения — business-process, 10.2");
        assertFalse(description.contains("11.6"), "11.6 — это раздел отмены, а не причины отклонения");
        assertTrue(description.contains("OTHER") && description.contains("включает"),
                "OTHER должен приходить в ответе справочника, а не добавляться интерфейсом");
    }

    @Test
    void cancellationCostsCanBeRecalculatedBeforeAccept() {
        String description = String.valueOf(operation(
                "/internal/v1/cancellation-requests/{cancellationId}/costs", "post")
                .get("description"));
        assertTrue(description.contains("повторять"), "Повторный вызов /costs должен быть разрешён");
        assertTrue(description.contains("сбрасывает подтверждение"),
                "Повторный /costs должен сбрасывать подтверждение финансового контролёра");
        assertTrue(description.contains("OPEN"), "Повторный вызов ограничен открытым запросом");
        assertTrue(description.contains("numeric(14,2)"),
                "Контракт фиксирует проверку суммы позиций и предела numeric(14,2)");
        assertTrue(description.contains("суммой позиций"),
                "Итог затрат должен сверяться с расшифровкой");
    }

    @Test
    void resubmitDocumentsT06AndT07Conditions() {
        String description = String.valueOf(operation("/internal/v1/requests/{requestId}/resubmit", "post")
                .get("description")).replaceAll("\\s+", " ");
        assertTrue(description.contains("согласований нет") && description.contains("CONTRACT_SIGNING"),
                "T07 должен быть привязан к отсутствию согласований");
        assertTrue(description.contains("согласования есть") && description.contains("IN_APPROVAL"),
                "T06 должен быть привязан к наличию согласований");
        assertTrue(description.contains("одном варианте"), "Сценарий одного варианта должен быть описан");
        assertFalse(description.contains("OFFER_SELECTION"),
                "Выбор из нескольких вариантов относится к П2, не к T10");
        assertTrue(description.contains("WITH_CONSTRUCTION") && description.contains("CONSTRUCTION"),
                "Стройка должна добавлять маршрут строительства");
        assertTrue(description.contains("T13"),
                "Этап CONSTRUCTION создаётся после заключения договора, а не на T06/T07");
    }

    @Test
    void cancellationMethodLinksToBusinessDocs() {
        String description = String.valueOf(schema("CancellationMethod").get("description"));
        assertTrue(description.contains("docs/business/business-process.md"),
                "Способ отмены описан в бизнес-процессе, а не в docs/system");
    }

    @Test
    void cancellationViewExposesUnilateralAvailabilityToAllParties() {
        Map<String, Object> property = asMap(properties("CancellationRequestView")
                .get("unilateralAvailable"), "CancellationRequestView.unilateralAvailable");
        assertEquals("boolean", property.get("type"));
        String description = String.valueOf(property.get("description"));
        assertTrue(description.contains("всем сторонам"),
                "Готовность T21b видна клиенту и оператору, а не только ролям оператора");
        assertTrue(description.contains("UNILATERAL"),
                "Описание фиксирует, что method становится UNILATERAL после решения");
    }

    @Test
    void updateRequestDataSupportsMergeSemantics() {
        String description = String.valueOf(schema("UpdateRequestDataPayload").get("description"));
        assertTrue(description.contains("поле пропущено"), "Должно быть описано сохранение пропущенного поля");
        assertTrue(description.contains("явный `null`"), "Должна быть описана очистка через null");
        assertTrue(description.contains("T10"), "Должна быть ссылка на обязательность полей при T10");

        for (String field : List.of("desiredDate", "contactName", "contactPhone", "discountPercent")) {
            Map<String, Object> property = asMap(properties("UpdateRequestDataPayload").get(field),
                    "UpdateRequestDataPayload." + field);
            assertEquals(Boolean.TRUE, property.get("nullable"),
                    field + " должен допускать явный null для очистки");
        }
        for (String field : List.of("address", "requestedSpeedMbps", "tariffType", "contractType")) {
            Map<String, Object> property = asMap(properties("UpdateRequestDataPayload").get(field),
                    "UpdateRequestDataPayload." + field);
            assertFalse(Boolean.TRUE.equals(property.get("nullable")),
                    field + " нельзя очищать через null");
        }

        String discount = String.valueOf(asMap(properties("UpdateRequestDataPayload").get("discountPercent"),
                "UpdateRequestDataPayload.discountPercent").get("description"));
        assertTrue(discount.contains("null"), "Для скидки должен быть описан явный null");
        assertTrue(discount.contains("пропущенное"), "Для скидки должно быть описано сохранение при пропуске");
    }

    @Test
    void weekThreeOperationsDocumentResponseSchemas() {
        assertEquals("#/components/schemas/StageView",
                responseSchemaRef("/internal/v1/stages/{stageId}/decision", "post", "200"));
        assertEquals("#/components/schemas/StageView",
                responseSchemaRef("/internal/v1/stages/{stageId}/return", "post", "200"));
        assertEquals("#/components/schemas/CancellationRequestView",
                responseSchemaRef("/internal/v1/cancellation-requests/{cancellationId}/costs", "post", "200"));
        assertEquals("#/components/schemas/CancellationRequestView",
                responseSchemaRef("/internal/v1/cancellation-requests/{cancellationId}/approve", "post", "200"));
        assertEquals("#/components/schemas/RequestPage",
                responseSchemaRef("/internal/v1/archive/requests", "get", "200"));
        assertEquals("#/components/schemas/ExportJobView",
                responseSchemaRef("/internal/v1/exports/requests", "post", "202"));
        assertEquals("#/components/schemas/ExportJobView",
                responseSchemaRef("/internal/v1/exports/{exportId}", "get", "200"));
    }

    /**
     * Новые операции должны жить в новых тегах: генератор создаёт по интерфейсу на тег,
     * и добавление метода в существующий RequestsApi/StagesApi сломало бы контроллеры.
     */
    @Test
    void weekThreeOperationsUseOnlyNewTags() {
        Set<String> usedTags = new HashSet<>();
        for (Map.Entry<String, String[]> entry : WEEK_THREE_OPERATIONS.entrySet()) {
            for (String method : entry.getValue()) {
                List<String> tags = asList(operation(entry.getKey(), method).get("tags"),
                        entry.getKey() + " " + method + ": tags");
                assertEquals(1, tags.size(), "У операции должен быть ровно один тег: "
                        + method.toUpperCase() + " " + entry.getKey());
                assertFalse(EXISTING_API_TAGS.contains(tags.get(0)),
                        "Операция " + method.toUpperCase() + " " + entry.getKey()
                                + " добавлена в существующий тег " + tags.get(0)
                                + " — это сломает реализующий его контроллер");
                usedTags.add(tags.get(0));
            }
        }
        assertEquals(WEEK_THREE_TAGS, usedTags,
                "Новые операции должны быть распределены по тегам недели 3");
    }

    /**
     * Канал событий и проверку билета вызывает только шлюз: пользовательского JWT у них
     * нет, поэтому глобальная схема (internalToken + bearerAuth) здесь не подходит.
     */
    @Test
    void internalServiceChannelsRequireOnlyInternalToken() {
        assertInternalTokenOnly("/internal/v1/events/stream", "get");
        assertInternalTokenOnly("/internal/v1/ws/ticket/redeem", "post");
    }

    /**
     * Управление сотрудниками — новый тег: операции не должны попасть в CompaniesApi,
     * который уже реализует контроллер регистрации компании.
     */
    @Test
    void companyMemberOperationsAreDeclaredWithOwnTagAndErrors() {
        for (Map.Entry<String, String[]> entry : COMPANY_MEMBER_OPERATIONS.entrySet()) {
            for (String method : entry.getValue()) {
                Map<String, Object> operation = operation(entry.getKey(), method);
                assertNotNull(operation.get("operationId"),
                        "У операции " + method.toUpperCase() + " " + entry.getKey() + " нет operationId");
                assertEquals(List.of("CompanyMembers"),
                        asList(operation.get("tags"), entry.getKey() + " " + method + ": tags"));
                Map<String, Object> responses = asMap(operation.get("responses"),
                        entry.getKey() + " " + method + ": responses");
                for (String status : List.of("401", "403", "404", "422")) {
                    assertTrue(responses.containsKey(status),
                            method.toUpperCase() + " " + entry.getKey() + " не описывает ответ " + status);
                }
            }
        }

        assertEquals("#/components/schemas/CompanyMemberList",
                responseSchemaRef("/internal/v1/companies/{companyId}/members", "get", "200"));
        assertEquals("#/components/schemas/CompanyMemberView",
                responseSchemaRef("/internal/v1/companies/{companyId}/members", "post", "201"));
        assertEquals("#/components/schemas/CompanyMemberView",
                responseSchemaRef("/internal/v1/companies/{companyId}/members/{userId}/roles",
                        "put", "200"));
        assertTrue(asMap(operation("/internal/v1/companies/{companyId}/members/{userId}", "delete")
                .get("responses"), "delete.responses").containsKey("204"));
        assertTrue(asMap(operation("/internal/v1/companies/{companyId}/members", "post")
                .get("responses"), "add.responses").containsKey("409"));
        assertTrue(asMap(operation("/internal/v1/companies/{companyId}/members/{userId}/roles", "put")
                .get("responses"), "roles.responses").containsKey("409"));

        assertEquals(Set.of("CLIENT_OWNER", "CLIENT_ADMIN", "CLIENT_REQUESTER"),
                new HashSet<>(asList(schema("CompanyRole").get("enum"), "CompanyRole.enum")),
                "CompanyRole должен перечислять только клиентские роли");
        assertEquals(Set.of("login", "roles"),
                new HashSet<>(asList(schema("AddCompanyMemberRequest").get("required"),
                        "AddCompanyMemberRequest.required")));
        assertEquals(Set.of("roles"),
                new HashSet<>(asList(schema("UpdateCompanyMemberRolesRequest").get("required"),
                        "UpdateCompanyMemberRolesRequest.required")));
        assertEquals(Set.of("userId", "login", "fullName", "roles", "addedAt"),
                new HashSet<>(asList(schema("CompanyMemberView").get("required"),
                        "CompanyMemberView.required")));
        assertEquals("#/components/schemas/CompanyRole",
                asMap(asMap(properties("CompanyMemberView").get("roles"), "CompanyMemberView.roles")
                        .get("items"), "CompanyMemberView.roles.items").get("$ref"));
        assertMinLength("AddCompanyMemberRequest", "login");
        assertEquals(1, ((Number) asMap(properties("AddCompanyMemberRequest").get("roles"),
                "AddCompanyMemberRequest.roles").get("minItems")).intValue());
        assertEquals("path", parameter("/internal/v1/companies/{companyId}/members", "get",
                "companyId").get("in"));
        Map<String, Object> userId = parameter(
                "/internal/v1/companies/{companyId}/members/{userId}/roles", "put", "userId");
        assertEquals("path", userId.get("in"));
        assertEquals(Boolean.TRUE, userId.get("required"));
        assertEquals("#/components/schemas/CompanyRole",
                asMap(asMap(properties("UpdateCompanyMemberRolesRequest").get("roles"),
                        "UpdateCompanyMemberRolesRequest.roles").get("items"),
                        "UpdateCompanyMemberRolesRequest.roles.items").get("$ref"));

        // uniqueItems свернул бы повторы в Set до валидации; контракт обещает 422.
        for (String schemaName : List.of("AddCompanyMemberRequest", "UpdateCompanyMemberRolesRequest")) {
            Map<String, Object> roles = asMap(properties(schemaName).get("roles"), schemaName + ".roles");
            assertFalse(Boolean.TRUE.equals(roles.get("uniqueItems")),
                    schemaName + ".roles не должен иметь uniqueItems: повторы ролей дают 422");
            assertTrue(String.valueOf(schema(schemaName).get("description")).contains("повтор"),
                    "Описание " + schemaName + " должно фиксировать поведение при повторе роли");
        }

        String registration = String.valueOf(operation("/internal/v1/companies", "post").get("description"));
        assertTrue(registration.contains("USER_ALREADY_IN_COMPANY"),
                "Регистрация компании должна описывать конфликт с активным членством");
        assertTrue(registration.contains("одна компания на аккаунт"),
                "Контракт регистрации должен фиксировать правило одна компания на аккаунт");
        assertTrue(registration.contains("REJECTED") && registration.contains("повторная подача"),
                "Контракт регистрации должен описывать повторную подачу отклонённой компании");
    }

    /**
     * Приглашения — отдельный тег и отдельный контроллер. Контракт фиксирует четыре
     * обязательных действия, адресата без членства и то, что до принятия доступны только
     * сведения приглашения, а не карточка заявки.
     */
    @Test
    void invitationOperationsAreDeclaredWithOwnTagAndResponseSchema() {
        for (Map.Entry<String, String[]> entry : INVITATION_OPERATIONS.entrySet()) {
            for (String method : entry.getValue()) {
                Map<String, Object> operation = operation(entry.getKey(), method);
                assertNotNull(operation.get("operationId"),
                        "У операции " + method.toUpperCase() + " " + entry.getKey() + " нет operationId");
                assertEquals(List.of("Invitations"),
                        asList(operation.get("tags"), entry.getKey() + " " + method + ": tags"));
                Map<String, Object> responses = asMap(operation.get("responses"),
                        entry.getKey() + " " + method + ": responses");
                assertTrue(responses.containsKey("401"),
                        method.toUpperCase() + " " + entry.getKey() + " не описывает ответ 401");
                String success = method.equals("get") || entry.getKey().contains("/accept")
                        || entry.getKey().contains("/reject") || entry.getKey().contains("/revoke")
                        ? "200" : "201";
                String expectedSchema = entry.getKey().equals("/internal/v1/requests/{requestId}/invitations")
                        && method.equals("get")
                        ? "RequestInvitationList" : "RequestInvitationView";
                assertEquals("#/components/schemas/" + expectedSchema,
                        responseSchemaRef(entry.getKey(), method, success),
                        method.toUpperCase() + " " + entry.getKey() + " возвращает " + expectedSchema);
            }
        }
        assertEquals("#/components/schemas/RequestInvitationView",
                responseSchemaRef("/internal/v1/requests/{requestId}/invitations", "post", "201"));
        assertEquals("#/components/schemas/RequestInvitationList",
                responseSchemaRef("/internal/v1/requests/{requestId}/invitations", "get", "200"));
        assertEquals(Set.of("content"),
                new HashSet<>(asList(schema("RequestInvitationList").get("required"),
                        "RequestInvitationList.required")));
        assertEquals("#/components/schemas/RequestInvitationView",
                asMap(asMap(properties("RequestInvitationList").get("content"),
                        "RequestInvitationList.content").get("items"),
                        "RequestInvitationList.content.items").get("$ref"));
        assertEquals(Set.of("PENDING", "ACCEPTED", "REJECTED", "REVOKED"),
                new HashSet<>(asList(schema("InvitationState").get("enum"), "InvitationState.enum")));
        assertEquals(Set.of("VIEWER"),
                new HashSet<>(asList(schema("InvitationAccessRole").get("enum"),
                        "InvitationAccessRole.enum")));
        assertEquals(Set.of("login"),
                new HashSet<>(asList(schema("CreateRequestInvitationPayload").get("required"),
                        "CreateRequestInvitationPayload.required")));
        assertMinLength("CreateRequestInvitationPayload", "login");
        assertTrue(asList(schema("NotificationEventType").get("enum"),
                        "NotificationEventType.enum").contains("REQUEST_INVITED"),
                "Адресату приглашения должно быть описано событие REQUEST_INVITED");
        String createDescription = String.valueOf(operation(
                "/internal/v1/requests/{requestId}/invitations", "post").get("description"));
        assertTrue(createDescription.contains("CLIENT_ADMIN") && createDescription.contains("USER_NOT_FOUND"),
                "Контракт создания приглашения должен фиксировать ограничения ролей и неизвестный логин");
        String getDescription = String.valueOf(operation("/internal/v1/invitations/{invitationId}", "get")
                .get("description"));
        assertTrue(getDescription.contains("без карточки"),
                "GET приглашения не должен раскрывать данные заявки до принятия");
        String listDescription = String.valueOf(operation(
                "/internal/v1/requests/{requestId}/invitations", "get").get("description"));
        assertTrue(listDescription.contains("CLIENT_ADMIN") && listDescription.contains("REJECTED"),
                "Список приглашений должен фиксировать права и состояния для отзыва из карточки");
        String auditEntryDescription = String.valueOf(schema("AuditEntry").get("description"));
        assertTrue(auditEntryDescription.contains("details") && auditEntryDescription.contains("отсутствуют"),
                "AuditEntry должен запрещать details и служебные поля в клиентской истории");
        assertTrue(auditEntryDescription.contains("requiredByRules"),
                "Клиентская история не должна раскрывать правила маршрутизации");
        assertTrue(auditEntryDescription.contains("actorId")
                        && auditEntryDescription.contains("сотрудников оператора"),
                "AuditEntry должен скрывать actorId/actorRole событий сотрудников оператора в клиентской истории");
        for (String field : List.of("actorId", "actorRole")) {
            Map<String, Object> property = asMap(properties("AuditEntry").get(field),
                    "AuditEntry." + field);
            assertTrue(String.valueOf(property.get("description")).contains("сотрудников оператора"),
                    "AuditEntry." + field + " должен описывать отсутствие в событиях оператора");
        }
        String routeDescription = String.valueOf(operation("/internal/v1/requests/{requestId}/route", "get")
                .get("description"));
        assertTrue(routeDescription.contains("принятому") && routeDescription.contains("отказа"),
                "Маршрут должен быть доступен по принятому приглашению и закрыт до/после отказа");
        for (String field : List.of("segment", "isGovCustomer", "capex", "constructionDays")) {
            Map<String, Object> property = asMap(properties("RequestView").get(field),
                    "RequestView." + field);
            assertTrue(String.valueOf(property.get("description")).toLowerCase()
                            .contains("не отдаётся клиенту"),
                    "RequestView." + field + " должен быть описан как недоступный клиенту (UI-08)");
        }
        String acceptDescription = String.valueOf(operation(
                "/internal/v1/invitations/{invitationId}/accept", "post").get("description"));
        assertTrue(acceptDescription.contains("удалённый черновик")
                        && acceptDescription.contains("ILLEGAL_TRANSITION"),
                "Контракт принятия должен запрещать принятие в удалённый черновик");
        String requestsListDescription = String.valueOf(operation("/internal/v1/requests", "get")
                .get("description"));
        assertTrue(requestsListDescription.contains("managerId")
                        && requestsListDescription.contains("MEMBERSHIP_REVOKED"),
                "Список заявок должен описывать область фильтра managerId и MEMBERSHIP_REVOKED");
        String requestCardDescription = String.valueOf(operation("/internal/v1/requests/{requestId}", "get")
                .get("description"));
        assertTrue(requestCardDescription.contains("segment")
                        && requestCardDescription.contains("MEMBERSHIP_REVOKED"),
                "Карточка должна описывать скрытые поля UI-08 и MEMBERSHIP_REVOKED");
    }

    private static void assertInternalTokenOnly(String path, String method) {
        List<Map<String, Object>> security = asList(operation(path, method).get("security"),
                path + " " + method + ": security");
        assertEquals(1, security.size(), "У " + method.toUpperCase() + " " + path
                + " должна быть ровно одна схема безопасности");
        assertEquals(Set.of("internalToken"), security.get(0).keySet(),
                "У " + method.toUpperCase() + " " + path + " допускается только X-Internal-Token");
    }

    private static Map<String, Object> operation(String path, String method) {
        Map<String, Object> paths = asMap(document.get("paths"), "paths");
        return asMap(asMap(paths.get(path), path).get(method), path + " " + method);
    }

    private static Map<String, Object> schema(String name) {
        Map<String, Object> components = asMap(document.get("components"), "components");
        Map<String, Object> schemas = asMap(components.get("schemas"), "components.schemas");
        return asMap(schemas.get(name), "components.schemas." + name);
    }

    private static Map<String, Object> properties(String schemaName) {
        Map<String, Object> merged = new HashMap<>();
        collectProperties(schema(schemaName), merged, "components.schemas." + schemaName);
        return merged;
    }

    private static void collectProperties(Map<String, Object> schema, Map<String, Object> target, String what) {
        Object reference = schema.get("$ref");
        if (reference instanceof String ref && ref.startsWith("#/components/schemas/")) {
            String name = ref.substring("#/components/schemas/".length());
            collectProperties(schema(name), target, ref);
        }
        Object properties = schema.get("properties");
        if (properties != null) {
            target.putAll(asMap(properties, what + ".properties"));
        }
        Object allOf = schema.get("allOf");
        if (allOf != null) {
            for (Object part : asList(allOf, what + ".allOf")) {
                collectProperties(asMap(part, what + ".allOf[]"), target, what + ".allOf[]");
            }
        }
    }

    private static Set<Object> required(String schemaName) {
        Set<Object> merged = new HashSet<>();
        collectRequired(schema(schemaName), merged);
        return merged;
    }

    private static void collectRequired(Map<String, Object> schema, Set<Object> target) {
        Object reference = schema.get("$ref");
        if (reference instanceof String ref && ref.startsWith("#/components/schemas/")) {
            collectRequired(schema(ref.substring("#/components/schemas/".length())), target);
        }
        Object required = schema.get("required");
        if (required != null) {
            target.addAll(asList(required, "required"));
        }
        Object allOf = schema.get("allOf");
        if (allOf != null) {
            for (Object part : asList(allOf, "allOf")) {
                collectRequired(asMap(part, "allOf[]"), target);
            }
        }
    }

    private static void assertMinLength(String schemaName, String field) {
        Map<String, Object> property = asMap(properties(schemaName).get(field),
                schemaName + "." + field);
        assertEquals(1, ((Number) property.get("minLength")).intValue(),
                schemaName + "." + field + " должен запрещать пустую строку");
    }

    private static Map<String, Object> parameter(String path, String method, String name) {
        List<Map<String, Object>> parameters = asList(operation(path, method).get("parameters"),
                path + " " + method + ": parameters");
        for (Map<String, Object> parameter : parameters) {
            Map<String, Object> resolved = resolveParameter(parameter);
            if (name.equals(resolved.get("name"))) {
                return resolved;
            }
        }
        return fail("У " + method.toUpperCase() + " " + path + " нет параметра " + name);
    }

    private static Map<String, Object> resolveParameter(Map<String, Object> parameter) {
        Object reference = parameter.get("$ref");
        if (reference instanceof String ref && ref.startsWith("#/components/parameters/")) {
            Map<String, Object> components = asMap(document.get("components"), "components");
            Map<String, Object> parameters = asMap(components.get("parameters"), "components.parameters");
            return asMap(parameters.get(ref.substring("#/components/parameters/".length())), ref);
        }
        return parameter;
    }

    private static String responseSchemaRef(String path, String method, String status) {
        Map<String, Object> responses = asMap(operation(path, method).get("responses"),
                path + " " + method + ": responses");
        Map<String, Object> response = asMap(responses.get(status),
                path + " " + method + ": response " + status);
        Map<String, Object> content = asMap(response.get("content"),
                path + " " + method + " " + status + ": content");
        Map<String, Object> media = asMap(content.get("application/json"),
                path + " " + method + " " + status + ": application/json");
        return (String) asMap(media.get("schema"),
                path + " " + method + " " + status + ": schema").get("$ref");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value, String what) {
        assertTrue(value instanceof Map<?, ?>, "Ожидался объект YAML: " + what);
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static <T> List<T> asList(Object value, String what) {
        assertTrue(value instanceof List<?>, "Ожидался список YAML: " + what);
        return (List<T>) value;
    }
}
