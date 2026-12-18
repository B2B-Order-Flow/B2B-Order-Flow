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
 */
@Component
public class ArchiveCursorReader {

    private static final int FETCH_SIZE = 500;

    private final EntityManager entityManager;

    public ArchiveCursorReader(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    public void stream(Specification<Request> specification, Consumer<Request> consumer) {
        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<Request> query = cb.createQuery(Request.class);
        Root<Request> root = query.from(Request.class);
        query.select(root)
                .where(specification.toPredicate(root, query, cb))
                .orderBy(cb.desc(root.<OffsetDateTime>get("createdAt")),
                        cb.desc(root.<UUID>get("id")));

        TypedQuery<Request> typedQuery = entityManager.createQuery(query);
        typedQuery.setHint("org.hibernate.fetchSize", FETCH_SIZE);
        typedQuery.setHint("org.hibernate.readOnly", true);
        try (Stream<Request> results = typedQuery.getResultStream()) {
            results.forEach(consumer);
        }
    }
}
