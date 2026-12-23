package com.b2borderflow.core.archive;

import com.b2borderflow.core.api.model.PageInfo;
import com.b2borderflow.core.api.model.RequestPage;
import com.b2borderflow.core.company.Company;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.error.ApiException;
import com.b2borderflow.core.error.Violation;
import com.b2borderflow.core.request.Request;
import com.b2borderflow.core.request.RequestAccessPolicy;
import com.b2borderflow.core.request.RequestRepository;
import com.b2borderflow.core.request.RequestStatus;
import com.b2borderflow.core.request.RequestViewFactory;
import com.b2borderflow.core.request.Segment;
import com.b2borderflow.core.security.CurrentUser;
import com.b2borderflow.core.security.CurrentUserProvider;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Поиск по архиву: без фильтра по статусу доступны только завершённые заявки.
 * Отдельного хранилища нет, поэтому политика доступа, фильтры и сортировка —
 * общие (docs/system/archive-export.md, 1 и 4).
 */
@Service
public class ArchiveService {

    private static final Set<Role> ARCHIVE_ROLES = Set.of(
            Role.CLIENT_OWNER, Role.CLIENT_REQUESTER,
            Role.SALES_MANAGER, Role.B2B_HEAD, Role.COORDINATOR);

    private static final Set<String> SORT_FIELDS = Set.of(
            "createdAt", "submittedAt", "closedAt", "number", "capex", "duration");

    /** Завершённые статусы: без явного фильтра архив отдаёт только их. */
    private static final Set<RequestStatus> COMPLETED_STATUSES = Set.of(
            RequestStatus.CLOSED, RequestStatus.REJECTED, RequestStatus.CANCELLED);

    private final RequestRepository requestRepository;
    private final RequestAccessPolicy accessPolicy;
    private final RequestViewFactory viewFactory;
    private final CurrentUserProvider currentUserProvider;
    private final ArchiveCursorReader cursorReader;

    public ArchiveService(RequestRepository requestRepository,
                          RequestAccessPolicy accessPolicy,
                          RequestViewFactory viewFactory,
                          CurrentUserProvider currentUserProvider,
                          ArchiveCursorReader cursorReader) {
        this.requestRepository = requestRepository;
        this.accessPolicy = accessPolicy;
        this.viewFactory = viewFactory;
        this.currentUserProvider = currentUserProvider;
        this.cursorReader = cursorReader;
    }

    @Transactional(readOnly = true)
    public RequestPage list(List<com.b2borderflow.core.api.model.RequestStatus> statuses,
                            List<String> segments, LocalDate closedFrom, LocalDate closedTo,
                            String timezone, int page, int size, String sort) {
        CurrentUser actor = currentUserProvider.current();
        return list(actor, new ArchiveFilter(
                statuses == null ? List.of() : statuses.stream()
                        .map(value -> RequestStatus.valueOf(value.name())).toList(),
                parseSegments(segments), closedFrom, closedTo, null, null,
                ArchiveFilter.parseTimezone(timezone)), page, size, sort);
    }

    @Transactional(readOnly = true)
    public RequestPage list(CurrentUser actor, ArchiveFilter filter, int page, int size, String sort) {
        requireArchiveRole(actor);
        Page<Request> result = requestRepository.findAll(specification(actor, filter),
                pageable(page, size, sort));
        return new RequestPage()
                .page(pageInfo(result))
                .content(viewFactory.toViews(result.getContent(), actor));
    }

    @Transactional(readOnly = true)
    public long count(CurrentUser actor, ArchiveFilter filter) {
        requireArchiveRole(actor);
        return requestRepository.count(specification(actor, filter));
    }

    /** CSV-выгрузка: те же фильтры и доступ, но чтение курсором без PageRequest. */
    @Transactional(readOnly = true)
    public void stream(CurrentUser actor, ArchiveFilter filter, Consumer<RequestExportRow> consumer) {
        requireArchiveRole(actor);
        cursorReader.stream(specification(actor, filter), consumer);
    }

    public void requireArchiveRole(CurrentUser actor) {
        actor.requireAnyRole(ARCHIVE_ROLES.toArray(Role[]::new));
    }

    private Specification<Request> specification(CurrentUser actor, ArchiveFilter filter) {
        Specification<Request> visible = accessPolicy.visibleTo(actor);
        Specification<Request> archiveFilter = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (!filter.statuses().isEmpty()) {
                predicates.add(root.get("status").in(filter.statuses()));
            } else {
                predicates.add(root.get("status").in(COMPLETED_STATUSES));
            }
            if (!filter.segments().isEmpty()) {
                predicates.add(root.get("segment").in(filter.segments()));
            }
            if (filter.closedFrom() != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("closedAt"),
                        filter.closedFrom().atStartOfDay(filter.timezone()).toOffsetDateTime()));
            }
            if (filter.closedTo() != null) {
                predicates.add(cb.lessThan(root.get("closedAt"),
                        filter.closedTo().plusDays(1).atStartOfDay(filter.timezone()).toOffsetDateTime()));
            }
            if (filter.companyId() != null) {
                predicates.add(cb.equal(root.get("companyId"), filter.companyId()));
            }
            if (filter.q() != null) {
                predicates.add(searchPredicate(root, query, cb, filter.q()));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };
        return visible.and(archiveFilter);
    }

    /**
     * Поиск по номеру, адресу и названию компании. Семантика совпадает с
     * полнотекстовым вектором: для пользователя важны эти три поля
     * (docs/system/archive-export.md, 4.1).
     */
    private static Predicate searchPredicate(Root<Request> root,
                                             jakarta.persistence.criteria.CriteriaQuery<?> query,
                                             jakarta.persistence.criteria.CriteriaBuilder cb,
                                             String q) {
        String pattern = "%" + q.toLowerCase(Locale.ROOT) + "%";
        Subquery<UUID> companySubquery = query.subquery(UUID.class);
        Root<Company> company = companySubquery.from(Company.class);
        companySubquery.select(company.get("id"))
                .where(cb.like(cb.lower(company.get("name")), pattern));
        return cb.or(
                cb.like(cb.lower(root.get("number")), pattern),
                cb.like(cb.lower(root.get("address")), pattern),
                root.get("companyId").in(companySubquery));
    }

    private static List<Segment> parseSegments(List<String> segments) {
        if (segments == null || segments.isEmpty()) {
            return List.of();
        }
        List<Segment> result = new ArrayList<>();
        for (String value : segments) {
            try {
                result.add(Segment.valueOf(value.trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ex) {
                throw ApiException.validation("Недопустимый сегмент архива",
                        List.of(new Violation("segment", "INVALID",
                                "Допустимы: SMB, LARGE, STRATEGIC")));
            }
        }
        return result;
    }

    private static Pageable pageable(int page, int size, String sort) {
        if (page < 0 || size < 1 || size > 100) {
            throw ApiException.validation("Некорректная пагинация",
                    List.of(new Violation("page", "INVALID", "page >= 0, size от 1 до 100")));
        }
        String property = "createdAt";
        Sort.Direction direction = Sort.Direction.DESC;
        if (sort != null && !sort.isBlank()) {
            String[] parts = sort.split(",", 2);
            String requested = parts[0].trim();
            if (!SORT_FIELDS.contains(requested)) {
                throw ApiException.validation("Недопустимое поле сортировки архива",
                        List.of(new Violation("sort", "INVALID", "Допустимые поля: " + SORT_FIELDS)));
            }
            property = requested.equals("duration") ? "durationSeconds" : requested;
            if (parts.length == 2) {
                try {
                    direction = Sort.Direction.fromString(parts[1].trim().toLowerCase(Locale.ROOT));
                } catch (IllegalArgumentException ex) {
                    throw ApiException.validation("Недопустимое направление сортировки",
                            List.of(new Violation("sort", "INVALID", "Допустимы: asc, desc")));
                }
            }
        }
        // id как вторичный ключ делает страницы стабильными при равных значениях
        // сортируемого поля и не даёт CSV пропустить или задвоить строку.
        Sort order = Sort.by(direction, property).and(Sort.by(direction, "id"));
        return PageRequest.of(page, size, order);
    }

    private static PageInfo pageInfo(Page<?> result) {
        return new PageInfo()
                .number(result.getNumber())
                .size(result.getSize())
                .totalElements(result.getTotalElements())
                .totalPages(result.getTotalPages());
    }
}
