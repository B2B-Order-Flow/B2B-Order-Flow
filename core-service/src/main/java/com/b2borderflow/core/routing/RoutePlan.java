package com.b2borderflow.core.routing;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Результат вычисления маршрута (docs/system/routing-rules.md, 6.2): сработавшие правила,
 * волны согласований и признак этапа «Стройка». Маршрут — объединение результатов правил.
 */
public record RoutePlan(List<RoutingRule> rules, boolean construction) {

    public RoutePlan {
        rules = List.copyOf(rules);
    }

    public List<RoutingRule> rulesFor(ApprovalType approvalType) {
        return rules.stream()
                .filter(rule -> rule.approvalType() == approvalType)
                .toList();
    }

    public boolean requires(ApprovalType approvalType) {
        return rules.stream().anyMatch(rule -> rule.approvalType() == approvalType);
    }

    public boolean requiresApprovals() {
        return !rules.isEmpty();
    }

    /** Виды согласований маршрута в порядке волн и объявления {@link ApprovalType}. */
    public Set<ApprovalType> approvalTypes() {
        EnumSet<ApprovalType> result = EnumSet.noneOf(ApprovalType.class);
        rules.forEach(rule -> result.add(rule.approvalType()));
        return Collections.unmodifiableSet(result);
    }

    /** Волна 1 — профильные согласования, выполняются параллельно. */
    public List<ApprovalType> wave1() {
        return approvalTypes().stream()
                .filter(ApprovalType::isProfile)
                .sorted()
                .toList();
    }

    /** Волна 2 — управленческое согласование, после профильных. */
    public List<ApprovalType> wave2() {
        return requires(ApprovalType.MANAGEMENT) ? List.of(ApprovalType.MANAGEMENT) : List.of();
    }

    /** Значения для {@code request_stage.required_by_rules}: объяснение, почему возник этап. */
    public List<String> requiredByRules() {
        return rules.stream().map(RoutingRule::code).toList();
    }

    /** Класс заявки — производный признак, а не вход правила (routing-rules.md, раздел 8). */
    public RequestClass requestClass() {
        if (!requiresApprovals()) {
            return RequestClass.STANDARD;
        }
        boolean large = requires(ApprovalType.PROCUREMENT) || requires(ApprovalType.MANAGEMENT);
        return large ? RequestClass.LARGE : RequestClass.EXTENDED;
    }

    /**
     * Снимок маршрута для фиксации на T06. Вторая волна восстанавливает его через
     * {@link #fromSnapshot(Map)}, чтобы смена порогов в {@code routing_config}
     * не меняла уже запланированные согласования до следующей пересборки.
     */
    public Map<String, Object> toSnapshot() {
        return Map.of(
                "rules", requiredByRules(),
                "construction", construction);
    }

    /** Восстанавливает зафиксированный маршрут из снимка T06. */
    public static RoutePlan fromSnapshot(Map<String, Object> snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        Object rawRules = snapshot.get("rules");
        if (!(rawRules instanceof List<?> codes)) {
            throw new IllegalArgumentException("В снимке маршрута нет списка rules");
        }
        List<RoutingRule> rules = new ArrayList<>(codes.size());
        for (Object code : codes) {
            if (!(code instanceof String text)) {
                throw new IllegalArgumentException("В снимке маршрута код правила не строка: " + code);
            }
            rules.add(RoutingRule.fromCode(text));
        }
        return new RoutePlan(rules, Boolean.TRUE.equals(snapshot.get("construction")));
    }
}
