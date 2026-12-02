package com.b2borderflow.core.request;

import com.b2borderflow.core.routing.RoutePlan;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Снимок маршрута T06 вместе с параметрами, на которые опираются решения
 * согласующих (docs/system/routing-rules.md, 3 и 7.1). Сравнение параметров
 * позволяет пересобрать маршрут, даже когда набор правил не изменился, но
 * изменилась область решения согласующего (например, скорость у финансового).
 */
public final class RouteSnapshots {

    private RouteSnapshots() {
    }

    /** Параметры маршрутизации на момент снимка; все значения — строки. */
    public static Map<String, Object> parameters(Request request, ServiceOffer offer) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (offer != null) {
            values.put("contractType", offer.getContractType() == null
                    ? null : offer.getContractType().name());
            values.put("tariffType", offer.getTariffType() == null
                    ? null : offer.getTariffType().name());
            values.put("discountPercent", offer.getDiscountPercent() == null
                    ? null : offer.getDiscountPercent().toPlainString());
            values.put("speedMbps", offer.getSpeedMbps() == null
                    ? null : offer.getSpeedMbps().toString());
        }
        values.put("debtAmount", request.getDebtAmount() == null
                ? null : request.getDebtAmount().toPlainString());
        values.put("isGovCustomer", Boolean.TRUE.equals(request.getGovCustomer()));
        values.put("segment", request.getSegment() == null ? null : request.getSegment().name());
        values.put("techResult", request.getTechResult());
        values.put("capex", request.getCapex() == null ? null : request.getCapex().toPlainString());
        values.put("constructionDays", request.getConstructionDays() == null
                ? null : request.getConstructionDays().toString());
        return values;
    }

    /** Снимок маршрута для {@code request.route_snapshot}: правила, стройка и параметры. */
    public static Map<String, Object> withParameters(RoutePlan plan, Request request,
                                                     ServiceOffer offer) {
        Map<String, Object> snapshot = new LinkedHashMap<>(plan.toSnapshot());
        snapshot.put("params", parameters(request, offer));
        return snapshot;
    }

    /**
     * Изменились ли параметры, на которые опираются решения. Старые снимки без
     * блока {@code params} сравниваются только по набору правил.
     */
    public static boolean parametersChanged(Map<String, Object> snapshot, Request request,
                                            ServiceOffer offer) {
        Object stored = snapshot.get("params");
        if (!(stored instanceof Map<?, ?> storedParams)) {
            return false;
        }
        return !canonical(storedParams).equals(canonical(parameters(request, offer)));
    }

    private static String canonical(Map<?, ?> values) {
        StringBuilder builder = new StringBuilder();
        values.entrySet().stream()
                .sorted((left, right) -> String.valueOf(left.getKey())
                        .compareTo(String.valueOf(right.getKey())))
                .forEach(entry -> builder.append(entry.getKey()).append('=')
                        .append(entry.getValue()).append('|'));
        return builder.toString();
    }
}
