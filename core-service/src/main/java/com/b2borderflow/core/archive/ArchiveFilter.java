package com.b2borderflow.core.archive;

import com.b2borderflow.core.api.model.ExportFilters;
import com.b2borderflow.core.error.ApiException;
import com.b2borderflow.core.error.Violation;
import com.b2borderflow.core.request.RequestStatus;
import com.b2borderflow.core.request.Segment;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Фильтр архива и CSV-выгрузки. Имена совпадают с контрактом
 * (docs/system/archive-export.md, 4). Поля из JSONB запрещены: неизвестный
 * ключ в {@code filters} возвращает {@code 422 VALIDATION_FAILED}.
 */
public record ArchiveFilter(List<RequestStatus> statuses, List<Segment> segments,
                            LocalDate closedFrom, LocalDate closedTo, String q, UUID companyId) {

    public ArchiveFilter {
        statuses = statuses == null ? List.of() : List.copyOf(statuses);
        segments = segments == null ? List.of() : List.copyOf(segments);
        q = q == null || q.isBlank() ? null : q.trim();
    }

    public static ArchiveFilter empty() {
        return new ArchiveFilter(List.of(), List.of(), null, null, null, null);
    }

    public static ArchiveFilter of(List<RequestStatus> statuses, List<Segment> segments,
                                   LocalDate closedFrom, LocalDate closedTo) {
        return new ArchiveFilter(statuses, segments, closedFrom, closedTo, null, null);
    }

    /** Разбор тела экспорта: неизвестные фильтры отклоняются, а не молча теряются. */
    public static ArchiveFilter fromPayload(ExportFilters filters) {
        if (filters == null) {
            return empty();
        }
        if (filters.getAdditionalProperties() != null && !filters.getAdditionalProperties().isEmpty()) {
            throw ApiException.validation("Недопустимые фильтры экспорта",
                    List.of(new Violation("filters", "UNSUPPORTED",
                            "Допустимы только колонки: q, companyId, status, segment, closedFrom, closedTo")));
        }
        List<RequestStatus> statuses = new ArrayList<>();
        if (filters.getStatus() != null) {
            for (com.b2borderflow.core.api.model.RequestStatus value : filters.getStatus()) {
                statuses.add(RequestStatus.valueOf(value.name()));
            }
        }
        List<Segment> segments = new ArrayList<>();
        if (filters.getSegment() != null) {
            for (ExportFilters.SegmentEnum value : filters.getSegment()) {
                segments.add(Segment.valueOf(value.name()));
            }
        }
        return new ArchiveFilter(statuses, segments, filters.getClosedFrom(), filters.getClosedTo(),
                filters.getQ(), filters.getCompanyId());
    }

    /** Снимок фильтров для JSONB: только примитивы, без зависимостей от DTO. */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        if (!statuses.isEmpty()) {
            map.put("status", statuses.stream().map(Enum::name).toList());
        }
        if (!segments.isEmpty()) {
            map.put("segment", segments.stream().map(Enum::name).toList());
        }
        if (closedFrom != null) {
            map.put("closedFrom", closedFrom.toString());
        }
        if (closedTo != null) {
            map.put("closedTo", closedTo.toString());
        }
        if (q != null) {
            map.put("q", q);
        }
        if (companyId != null) {
            map.put("companyId", companyId.toString());
        }
        return map;
    }

    /** Восстановление фильтра из снимка задания. */
    public static ArchiveFilter fromMap(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return empty();
        }
        List<RequestStatus> statuses = new ArrayList<>();
        for (String value : strings(map.get("status"))) {
            statuses.add(RequestStatus.valueOf(value));
        }
        List<Segment> segments = new ArrayList<>();
        for (String value : strings(map.get("segment"))) {
            segments.add(Segment.valueOf(value));
        }
        LocalDate from = map.get("closedFrom") == null ? null : LocalDate.parse(String.valueOf(map.get("closedFrom")));
        LocalDate to = map.get("closedTo") == null ? null : LocalDate.parse(String.valueOf(map.get("closedTo")));
        String q = map.get("q") == null ? null : String.valueOf(map.get("q"));
        UUID companyId = map.get("companyId") == null ? null : UUID.fromString(String.valueOf(map.get("companyId")));
        return new ArchiveFilter(statuses, segments, from, to, q, companyId);
    }

    private static List<String> strings(Object value) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        throw new IllegalArgumentException("Ожидался список фильтров, получено: "
                + value.getClass().getSimpleName());
    }
}
