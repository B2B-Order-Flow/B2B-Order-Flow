package com.b2borderflow.core.request;

import com.b2borderflow.core.api.model.PageInfo;
import com.b2borderflow.core.api.model.RequestRevisionPage;
import com.b2borderflow.core.api.model.RequestRevisionView;
import com.b2borderflow.core.api.model.RevisionChange;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Ревизии заявки (docs/system/domain-model.md, 4.2): неизменяемые снимки
 * параметров заявки и предложения услуги. Снимок создаётся при отправке,
 * доработке и пересборке маршрута; отличия считаются по соседним ревизиям.
 */
@Service
public class RequestRevisionService {

    private final RequestRevisionRepository revisionRepository;
    private final Clock clock;

    public RequestRevisionService(RequestRevisionRepository revisionRepository, Clock clock) {
        this.revisionRepository = revisionRepository;
        this.clock = clock;
    }

    @Transactional
    public RequestRevision create(Request request, ServiceOffer offer, RevisionReason reason, UUID actorId) {
        int revisionNo = revisionRepository.findTopByRequestIdOrderByRevisionNoDesc(request.getId())
                .map(revision -> revision.getRevisionNo() + 1)
                .orElse(1);
        RequestRevision revision = new RequestRevision();
        revision.setRequestId(request.getId());
        revision.setRevisionNo(revisionNo);
        revision.setReason(reason);
        revision.setCreatedBy(actorId);
        revision.setParamsSnapshot(snapshot(request, offer));
        return revisionRepository.saveAndFlush(revision);
    }

    /** Снимок параметров, влияющих на маршрут и коммерческие условия. */
    public Map<String, Object> snapshot(Request request, ServiceOffer offer) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        put(snapshot, "address", request.getAddress());
        put(snapshot, "requestedSpeedMbps", request.getRequestedSpeedMbps());
        put(snapshot, "desiredDate",
                request.getDesiredDate() == null ? null : request.getDesiredDate().toString());
        put(snapshot, "contactName", request.getContactName());
        put(snapshot, "contactPhone", request.getContactPhone());
        put(snapshot, "contractPreference",
                request.getContractPreference() == null ? null : request.getContractPreference().name());
        put(snapshot, "clientComment", request.getClientComment());
        if (offer != null) {
            put(snapshot, "tariffType", offer.getTariffType() == null ? null : offer.getTariffType().name());
            put(snapshot, "discountPercent",
                    offer.getDiscountPercent() == null ? null : offer.getDiscountPercent().toPlainString());
            put(snapshot, "speedMbps", offer.getSpeedMbps());
            put(snapshot, "contractType",
                    offer.getContractType() == null ? null : offer.getContractType().name());
        }
        return snapshot;
    }

    @Transactional(readOnly = true)
    public RequestRevisionPage list(UUID requestId, int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw com.b2borderflow.core.error.ApiException.validation("Некорректная пагинация",
                    List.of(new com.b2borderflow.core.error.Violation(
                            "page", "INVALID", "page >= 0, size от 1 до 100")));
        }
        PageRequest request = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "revisionNo"));
        var result = revisionRepository.findByRequestId(requestId, request);

        List<RequestRevision> all = revisionRepository.findAllByRequestIdOrderByRevisionNoAsc(requestId);
        Map<Integer, Map<String, Object>> previousByNo = new HashMap<>();
        Map<String, Object> previous = Map.of();
        for (RequestRevision revision : all) {
            previousByNo.put(revision.getRevisionNo(), previous);
            previous = revision.getParamsSnapshot() == null ? Map.of() : revision.getParamsSnapshot();
        }

        return new RequestRevisionPage()
                .content(result.getContent().stream()
                        .map(revision -> toView(revision,
                                previousByNo.getOrDefault(revision.getRevisionNo(), Map.of())))
                        .toList())
                .page(new PageInfo()
                        .number(result.getNumber())
                        .size(result.getSize())
                        .totalElements(result.getTotalElements())
                        .totalPages(result.getTotalPages()));
    }

    private RequestRevisionView toView(RequestRevision revision, Map<String, Object> previous) {
        Map<String, Object> current = revision.getParamsSnapshot() == null
                ? Map.of() : revision.getParamsSnapshot();
        return new RequestRevisionView()
                .id(revision.getId())
                .revisionNo(revision.getRevisionNo())
                .reason(com.b2borderflow.core.api.model.RevisionReason.fromValue(
                        revision.getReason().name()))
                .createdBy(revision.getCreatedBy())
                .createdAt(revision.getCreatedAt())
                .params(current)
                .changes(changes(previous, current));
    }

    private static List<RevisionChange> changes(Map<String, Object> previous, Map<String, Object> current) {
        Set<String> fields = new LinkedHashSet<>();
        fields.addAll(previous.keySet());
        fields.addAll(current.keySet());
        List<RevisionChange> changes = new ArrayList<>();
        fields.stream().sorted(Comparator.naturalOrder()).forEach(field -> {
            String before = text(previous.get(field));
            String after = text(current.get(field));
            if (!Objects.equals(before, after)) {
                changes.add(new RevisionChange()
                        .field(field)
                        .previousValue(before)
                        .newValue(after));
            }
        });
        return changes;
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static void put(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    /** Служебное время ревизии для аудита. */
    public OffsetDateTime now() {
        return OffsetDateTime.now(clock);
    }
}
