package com.b2borderflow.core.request;

import com.b2borderflow.core.api.model.RequestView;
import com.b2borderflow.core.audit.AuditAction;
import com.b2borderflow.core.audit.AuditService;
import com.b2borderflow.core.domain.Role;
import com.b2borderflow.core.error.ApiException;
import com.b2borderflow.core.security.CurrentUser;
import com.b2borderflow.core.security.CurrentUserProvider;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Новая заявка на основе отклонённой (EC-01). Копируются клиентские поля и
 * выбранное предложение услуги, но не служебные результаты проверок: новая
 * заявка проходит маршрут заново (docs/business/scenarios.md, 10, шаг 6).
 */
@Service
public class FollowUpService {

    private final RequestRepository requestRepository;
    private final ServiceOfferRepository serviceOfferRepository;
    private final RequestAccessPolicy accessPolicy;
    private final RequestViewFactory viewFactory;
    private final RequestNumberGenerator numberGenerator;
    private final CurrentUserProvider currentUserProvider;
    private final AuditService auditService;
    private final Clock clock;

    public FollowUpService(RequestRepository requestRepository,
                           ServiceOfferRepository serviceOfferRepository,
                           RequestAccessPolicy accessPolicy,
                           RequestViewFactory viewFactory,
                           RequestNumberGenerator numberGenerator,
                           CurrentUserProvider currentUserProvider,
                           AuditService auditService,
                           Clock clock) {
        this.requestRepository = requestRepository;
        this.serviceOfferRepository = serviceOfferRepository;
        this.accessPolicy = accessPolicy;
        this.viewFactory = viewFactory;
        this.numberGenerator = numberGenerator;
        this.currentUserProvider = currentUserProvider;
        this.auditService = auditService;
        this.clock = clock;
    }

    @Transactional
    public RequestView createFromRejected(UUID sourceRequestId, long expectedVersion) {
        CurrentUser actor = currentUserProvider.current();
        actor.requireAnyRole(Role.CLIENT_OWNER, Role.CLIENT_REQUESTER);
        actor.requireActiveCompanyId();

        Request source = requestRepository.findByIdAndDeletedAtIsNull(sourceRequestId)
                .orElseThrow(() -> ApiException.notFound("Заявка не найдена"));
        accessPolicy.assertCanView(source, actor);
        RequestService.requireVersion(source, expectedVersion);
        if (source.getStatus() != RequestStatus.REJECTED) {
            throw ApiException.illegalTransition("Новую заявку можно создать только из отклонённой");
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        Request target = new Request();
        target.setNumber(numberGenerator.next());
        target.setCompanyId(source.getCompanyId());
        target.setCreatedBy(actor.id());
        target.setParentRequestId(source.getId());
        target.setStatus(RequestStatus.DRAFT);
        target.setStatusChangedAt(now);
        target.setCommitmentLevel((short) 0);
        target.setIntegrationError(false);
        copyClientFields(source, target);
        Request saved = requestRepository.save(target);

        ServiceOffer sourceOffer = source.getSelectedOfferId() == null
                ? null
                : serviceOfferRepository.findById(source.getSelectedOfferId()).orElse(null);
        ServiceOffer offer = new ServiceOffer();
        offer.setRequestId(saved.getId());
        offer.setPosition(1);
        offer.setStatus(OfferStatus.SELECTED);
        offer.setTariffType(sourceOffer == null ? TariffType.STANDARD : sourceOffer.getTariffType());
        offer.setSpeedMbps(sourceOffer != null && sourceOffer.getSpeedMbps() != null
                ? sourceOffer.getSpeedMbps()
                : source.getRequestedSpeedMbps());
        offer.setDiscountPercent(sourceOffer == null ? null : sourceOffer.getDiscountPercent());
        offer.setPriceRub(sourceOffer == null ? null : sourceOffer.getPriceRub());
        offer.setTermMonths(sourceOffer == null ? null : sourceOffer.getTermMonths());
        offer.setContractType(sourceOffer != null
                ? sourceOffer.getContractType()
                : (source.getContractPreference() == null ? ContractType.OFFER : source.getContractPreference()));
        ServiceOffer savedOffer = serviceOfferRepository.save(offer);

        saved.setSelectedOfferId(savedOffer.getId());
        requestRepository.saveAndFlush(saved);

        auditService.record(actor, saved.getCompanyId(), saved.getId(),
                AuditAction.REQUEST_FROM_REJECTED_CREATED, "REQUEST", saved.getId(),
                null, RequestStatus.DRAFT.name(), "Создана на основе отклонённой заявки",
                Map.of("parentRequestId", source.getId().toString(),
                        "parentNumber", source.getNumber()));
        return viewFactory.toView(saved, actor, List.of());
    }

    private static void copyClientFields(Request source, Request target) {
        target.setAddress(source.getAddress());
        target.setRequestedSpeedMbps(source.getRequestedSpeedMbps());
        target.setDesiredDate(source.getDesiredDate());
        target.setContactName(source.getContactName());
        target.setContactPhone(source.getContactPhone());
        target.setContractPreference(source.getContractPreference());
        target.setClientComment(source.getClientComment());
    }
}
