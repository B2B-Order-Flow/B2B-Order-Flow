package com.b2borderflow.core.dictionary;

import com.b2borderflow.core.api.model.DictionaryItem;
import com.b2borderflow.core.api.model.DictionaryName;
import com.b2borderflow.core.api.model.DictionaryParty;
import com.b2borderflow.core.api.model.DictionaryView;
import com.b2borderflow.core.api.model.StageType;
import com.b2borderflow.core.cancellation.CancelReason;
import com.b2borderflow.core.cancellation.CancelReasonRepository;
import com.b2borderflow.core.error.ApiException;
import com.b2borderflow.core.request.RejectionReason;
import com.b2borderflow.core.request.RejectionReasonRepository;
import com.b2borderflow.core.sla.PauseReason;
import com.b2borderflow.core.sla.PauseReasonRepository;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Справочники причин и типов (docs/system/api-contract.md, 6.11). Для
 * {@code rejection-reasons} можно сузить список шагом {@code stageType};
 * {@code OTHER} возвращается всегда — он допустим на любом шаге.
 */
@Service
public class DictionaryService {

    private final PauseReasonRepository pauseReasonRepository;
    private final RejectionReasonRepository rejectionReasonRepository;
    private final CancelReasonRepository cancelReasonRepository;

    public DictionaryService(PauseReasonRepository pauseReasonRepository,
                             RejectionReasonRepository rejectionReasonRepository,
                             CancelReasonRepository cancelReasonRepository) {
        this.pauseReasonRepository = pauseReasonRepository;
        this.rejectionReasonRepository = rejectionReasonRepository;
        this.cancelReasonRepository = cancelReasonRepository;
    }

    @Transactional(readOnly = true)
    public DictionaryView get(DictionaryName name, StageType stageType) {
        List<DictionaryItem> items = switch (name) {
            case PAUSE_REASONS -> pauseReasons();
            case REJECTION_REASONS -> rejectionReasons(stageType);
            case CANCEL_REASONS -> cancelReasons();
            case CONTRACT_TYPES -> contractTypes();
            case ATTACHMENT_KINDS -> attachmentKinds();
        };
        return new DictionaryView().name(name).items(items);
    }

    private List<DictionaryItem> pauseReasons() {
        return pauseReasonRepository.findByActiveTrueOrderByCodeAsc().stream()
                .map(this::pauseItem)
                .toList();
    }

    private DictionaryItem pauseItem(PauseReason reason) {
        return new DictionaryItem()
                .code(reason.getCode().name())
                .title(reason.getTitle())
                .automatic(reason.isAutomatic());
    }

    private List<DictionaryItem> rejectionReasons(StageType stageType) {
        return rejectionReasonRepository.findByActiveTrueOrderByTitleAsc().stream()
                .filter(reason -> includeRejectionReason(reason, stageType))
                .map(this::rejectionItem)
                .toList();
    }

    private static boolean includeRejectionReason(RejectionReason reason, StageType stageType) {
        if ("OTHER".equals(reason.getCode())) {
            return true;
        }
        if (stageType == null) {
            return true;
        }
        return reason.getStageType() == null || reason.getStageType().equals(stageType.name());
    }

    private DictionaryItem rejectionItem(RejectionReason reason) {
        DictionaryItem item = new DictionaryItem()
                .code(reason.getCode())
                .title(reason.getTitle());
        if (reason.getStageType() != null) {
            item.stageType(StageType.valueOf(reason.getStageType()));
        }
        return item;
    }

    private List<DictionaryItem> cancelReasons() {
        return cancelReasonRepository.findByActiveTrueOrderByPartyAscTitleAsc().stream()
                .map(this::cancelItem)
                .toList();
    }

    private DictionaryItem cancelItem(CancelReason reason) {
        return new DictionaryItem()
                .code(reason.getCode())
                .title(reason.getTitle())
                .party(DictionaryParty.fromValue(reason.getParty()))
                .requiresComment(reason.isRequiresComment());
    }

    private static List<DictionaryItem> contractTypes() {
        return List.of(
                new DictionaryItem().code("OFFER").title("Договор-оферта"),
                new DictionaryItem().code("STANDARD").title("Типовой договор оператора"),
                new DictionaryItem().code("CLIENT_FORM").title("Форма договора клиента"));
    }

    private static List<DictionaryItem> attachmentKinds() {
        return List.of(
                new DictionaryItem().code("CONTRACT").title("Договор"),
                new DictionaryItem().code("ACT").title("Акт"),
                new DictionaryItem().code("DISAGREEMENT_PROTOCOL").title("Протокол разногласий"),
                new DictionaryItem().code("OTHER").title("Другое"));
    }

    /** Неизвестный справочник — {@code 404 NOT_FOUND} по контракту. */
    public static DictionaryName parse(String name) {
        try {
            return DictionaryName.fromValue(name);
        } catch (IllegalArgumentException ex) {
            throw ApiException.notFound("Справочник не найден: " + name);
        }
    }
}
