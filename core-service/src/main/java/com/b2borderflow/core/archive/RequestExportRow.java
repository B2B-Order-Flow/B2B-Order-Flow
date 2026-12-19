package com.b2borderflow.core.archive;

import com.b2borderflow.core.request.RequestStatus;
import com.b2borderflow.core.request.Segment;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Проекция заявки для CSV-выгрузки: в память попадают только поля выгрузки,
 * без управляемых сущностей и без удержания их в persistence context.
 */
public record RequestExportRow(
        UUID id,
        String number,
        RequestStatus status,
        UUID companyId,
        String address,
        String requestClass,
        Segment segment,
        String techResult,
        short commitmentLevel,
        OffsetDateTime createdAt,
        OffsetDateTime submittedAt,
        OffsetDateTime closedAt,
        LocalDate desiredDate,
        Integer requestedSpeedMbps,
        String contractNumber,
        BigDecimal capex,
        UUID managerId) {
}
