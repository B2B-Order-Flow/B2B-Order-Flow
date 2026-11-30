package com.b2borderflow.core.approval;

import com.b2borderflow.core.request.Request;
import com.b2borderflow.core.request.ServiceOffer;
import com.b2borderflow.core.routing.ApprovalType;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Область решения согласующего (docs/system/routing-rules.md, 7.1). В снимок
 * попадают только параметры, на которые опирается конкретный вид согласования;
 * по хэшу снимка при пересборке решается, сохраняется решение или теряет силу.
 */
@Component
public class ApprovalScope {

    public Map<String, Object> snapshot(Request request, ServiceOffer offer, ApprovalType type,
                                        List<UUID> profileDecisionIds) {
        Map<String, Object> values = new LinkedHashMap<>();
        switch (type) {
            case LEGAL -> {
                values.put("contractType", name(offer == null ? null : offer.getContractType()));
                values.put("isGovCustomer", Boolean.TRUE.equals(request.getGovCustomer()));
            }
            case FINANCE -> {
                values.put("tariffType", name(offer == null ? null : offer.getTariffType()));
                values.put("discountPercent", money(offer == null ? null : offer.getDiscountPercent()));
                values.put("speedMbps", offer == null || offer.getSpeedMbps() == null
                        ? null : offer.getSpeedMbps().toString());
                values.put("debtAmount", money(request.getDebtAmount()));
                values.put("techResult", request.getTechResult());
                values.put("capex", money(request.getCapex()));
            }
            case PROCUREMENT -> {
                values.put("techResult", request.getTechResult());
                values.put("capex", money(request.getCapex()));
                values.put("constructionDays", request.getConstructionDays() == null
                        ? null : request.getConstructionDays().toString());
            }
            case MANAGEMENT -> {
                values.put("segment", request.getSegment() == null ? null : request.getSegment().name());
                values.put("capex", money(request.getCapex()));
                List<String> decisions = new ArrayList<>();
                if (profileDecisionIds != null) {
                    profileDecisionIds.stream().filter(java.util.Objects::nonNull)
                            .map(UUID::toString).sorted().forEach(decisions::add);
                }
                values.put("profileDecisions", String.join(",", decisions));
            }
            default -> throw new IllegalArgumentException("Неизвестный вид согласования: " + type);
        }
        return values;
    }

    /** Устойчивый хэш снимка: ключи сортируются, значения приводятся к строке. */
    public String hash(Map<String, Object> snapshot) {
        StringBuilder canonical = new StringBuilder();
        snapshot.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> canonical.append(entry.getKey()).append('=')
                        .append(entry.getValue() == null ? "null" : entry.getValue())
                        .append('|'));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 недоступен", ex);
        }
    }

    private static String name(Enum<?> value) {
        return value == null ? null : value.name();
    }

    private static String money(BigDecimal value) {
        return value == null ? null : value.toPlainString();
    }
}
