package com.b2borderflow.core.archive;

import com.b2borderflow.core.request.Request;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Component;

/**
 * Курсорное чтение заявок для CSV-выгрузки (docs/system/nfr.md, раздел 4):
 * выборка не загружается целиком в память, строки читаются потоком с fetchSize.
 * Запрашивается DTO-проекция, поэтому Hibernate не удерживает сущности Request
 * в persistence context до конца транзакции.
 */
@Component
public class ArchiveCursorReader {

    private static final int FETCH_SIZE = 500;

    private final EntityManager entityManager;

    public ArchiveCursorReader(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    public void stream(Specification<Request> specification,
                       Consumer<RequestExportRow> consumer) {
        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<RequestExportRow> query = cb.createQuery(RequestExportRow.class);
        Root<Request> root = query.from(Request.class);
        query.select(cb.construct(RequestExportRow.class,
                        root.get("id"),
                        root.get("number"),
                        root.get("status"),
                        root.get("companyId"),
                        root.get("address"),
                        root.get("requestClass"),
                        root.get("segment"),
                        root.get("techResult"),
                        root.get("commitmentLevel"),
                        root.get("createdAt"),
                        root.get("submittedAt"),
                        root.get("closedAt"),
                        root.get("desiredDate"),
                        root.get("requestedSpeedMbps"),
                        root.get("contractNumber"),
                        root.get("capex"),
                        root.get("managerId")))
                .where(specification.toPredicate(root, query, cb))
                .orderBy(cb.desc(root.<OffsetDateTime>get("createdAt")),
                        cb.desc(root.<UUID>get("id")));

        TypedQuery<RequestExportRow> typedQuery = entityManager.createQuery(query);
        typedQuery.setHint("org.hibernate.fetchSize", FETCH_SIZE);
        typedQuery.setHint("org.hibernate.readOnly", true);
        try (Stream<RequestExportRow> results = typedQuery.getResultStream()) {
            results.forEach(consumer);
        }
    }
}
