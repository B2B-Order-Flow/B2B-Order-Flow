package com.b2borderflow.core.archive;

import com.b2borderflow.core.approval.ApprovalDecision;
import com.b2borderflow.core.approval.ApprovalDecisionRepository;
import com.b2borderflow.core.audit.AuditLog;
import com.b2borderflow.core.audit.AuditLogRepository;
import com.b2borderflow.core.audit.ClientHistoryVisibility;
import com.b2borderflow.core.cancellation.CancellationRequest;
import com.b2borderflow.core.cancellation.CancellationRequestRepository;
import com.b2borderflow.core.company.Company;
import com.b2borderflow.core.company.CompanyRepository;
import com.b2borderflow.core.request.Request;
import com.b2borderflow.core.request.RequestAccessPolicy;
import com.b2borderflow.core.request.RequestRepository;
import com.b2borderflow.core.request.RequestRevision;
import com.b2borderflow.core.request.RequestRevisionRepository;
import com.b2borderflow.core.request.RequestStage;
import com.b2borderflow.core.request.RequestStageRepository;
import com.b2borderflow.core.request.ServiceOffer;
import com.b2borderflow.core.request.ServiceOfferRepository;
import com.b2borderflow.core.security.CurrentUser;
import com.b2borderflow.core.sla.SlaTimer;
import com.b2borderflow.core.sla.SlaTimerRepository;
import com.b2borderflow.core.user.AppUser;
import com.b2borderflow.core.user.AppUserRepository;
import java.awt.Color;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Component;

/**
 * PDF-досье одной заявки: параметры, предложения, этапы всех версий маршрута,
 * решения, ревизии, SLA, отмена и история (docs/system/archive-export.md, 3).
 * Клиентская версия не содержит исполнителей, решений, SLA и внутренних
 * комментариев (roles.md, 6.5).
 */
@Component
public class PdfDossierWriter {

    private static final float MARGIN = 46f;
    private static final float BODY_SIZE = 9.5f;
    private static final float HEADING_SIZE = 13f;
    private static final float LINE_HEIGHT = 13f;

    private final RequestRepository requestRepository;
    private final CompanyRepository companyRepository;
    private final ServiceOfferRepository offerRepository;
    private final RequestStageRepository stageRepository;
    private final ApprovalDecisionRepository decisionRepository;
    private final RequestRevisionRepository revisionRepository;
    private final AuditLogRepository auditRepository;
    private final SlaTimerRepository slaTimerRepository;
    private final CancellationRequestRepository cancellationRepository;
    private final AppUserRepository userRepository;
    private final RequestAccessPolicy accessPolicy;

    public PdfDossierWriter(RequestRepository requestRepository,
                            CompanyRepository companyRepository,
                            ServiceOfferRepository offerRepository,
                            RequestStageRepository stageRepository,
                            ApprovalDecisionRepository decisionRepository,
                            RequestRevisionRepository revisionRepository,
                            AuditLogRepository auditRepository,
                            SlaTimerRepository slaTimerRepository,
                            CancellationRequestRepository cancellationRepository,
                            AppUserRepository userRepository,
                            RequestAccessPolicy accessPolicy) {
        this.requestRepository = requestRepository;
        this.companyRepository = companyRepository;
        this.offerRepository = offerRepository;
        this.stageRepository = stageRepository;
        this.decisionRepository = decisionRepository;
        this.revisionRepository = revisionRepository;
        this.auditRepository = auditRepository;
        this.slaTimerRepository = slaTimerRepository;
        this.cancellationRepository = cancellationRepository;
        this.userRepository = userRepository;
        this.accessPolicy = accessPolicy;
    }

    public int write(ExportJob job, CurrentUser user, Path file) {
        Request request = requestRepository.findByIdAndDeletedAtIsNull(job.getRequestId())
                .orElseThrow(() -> new IllegalStateException("Заявка для PDF-досье не найдена"));
        accessPolicy.assertCanView(request, user);
        boolean clientView = user.activeRole().isClientRole();

        List<RequestStage> stages = stageRepository.findByRequestIdOrderByCreatedAtAsc(request.getId());
        List<UUID> stageIds = stages.stream().map(RequestStage::getId).toList();
        List<ApprovalDecision> decisions = clientView || stageIds.isEmpty()
                ? List.of()
                : decisionRepository.findByStageIdInOrderByDecidedAtAsc(stageIds);
        List<RequestRevision> revisions =
                revisionRepository.findAllByRequestIdOrderByRevisionNoAsc(request.getId());
        List<AuditLog> history =
                auditRepository.findByRequestIdOrderByCreatedAtAsc(request.getId(), Pageable.unpaged())
                        .getContent();
        if (clientView) {
            history = history.stream().filter(ClientHistoryVisibility::isVisible).toList();
        }
        List<SlaTimer> timers = clientView
                ? List.of()
                : slaTimerRepository.findByRequestIdOrderByCreatedAtAsc(request.getId());
        List<CancellationRequest> cancellations =
                cancellationRepository.findByRequestIdOrderByRequestedAtDesc(request.getId());
        Company company = companyRepository.findById(request.getCompanyId()).orElse(null);
        List<ServiceOffer> offers =
                offerRepository.findByRequestIdOrderByPositionAsc(request.getId());
        Map<UUID, String> userNames = userNames(stages, decisions, history, request);

        try (PDDocument document = new PDDocument();
             InputStream fontStream = fontStream()) {
            PDType0Font font = PDType0Font.load(document, fontStream);
            DocWriter writer = new DocWriter(document, font);
            writer.heading("Досье заявки " + text(request.getNumber()));
            writer.paragraph("Сформировано " + OffsetDateTime.now() + " (UTC)");
            writer.blank();

            writer.heading("Основное");
            writer.label("Компания", company == null ? null : company.getName());
            writer.label("Адрес", request.getAddress());
            writer.label("Статус", request.getStatus().name());
            writer.label("Класс заявки", request.getRequestClass());
            if (!clientView) {
                writer.label("Сегмент", request.getSegment() == null ? null : request.getSegment().name());
            }
            writer.label("Уровень обязательств", String.valueOf(request.getCommitmentLevel()));
            writer.label("Создана", date(request.getCreatedAt()));
            writer.label("Отправлена", date(request.getSubmittedAt()));
            writer.label("Закрыта", date(request.getClosedAt()));
            writer.label("Результат ТВ", request.getTechResult());
            if (!clientView) {
                writer.label("CAPEX", money(request.getCapex()));
            }
            writer.label("Договор", request.getContractNumber());
            writer.label("Договор заключён", date(request.getContractConcludedAt()));
            writer.blank();

            writer.heading("Коммерческие условия");
            if (offers.isEmpty()) {
                writer.paragraph("Предложения услуги не зафиксированы.");
            } else {
                for (ServiceOffer offer : offers) {
                    writer.paragraph("Вариант " + offer.getPosition() + " · " + offer.getStatus().name()
                            + " · тариф " + offer.getTariffType().name()
                            + " · скорость " + text(offer.getSpeedMbps()) + " Мбит/с"
                            + " · скидка " + money(offer.getDiscountPercent()) + " %"
                            + " · цена " + money(offer.getPriceRub()) + " руб."
                            + " · срок " + text(offer.getTermMonths()) + " мес."
                            + " · договор " + offer.getContractType().name());
                }
            }
            writer.blank();

            writer.heading("Маршрут и этапы");
            if (stages.isEmpty()) {
                writer.paragraph("Этапы ещё не созданы.");
            } else {
                for (RequestStage stage : stages) {
                    StringBuilder line = new StringBuilder();
                    line.append("v").append(stage.getRouteVersion()).append(" · ")
                            .append(stage.getType().name()).append(" · ")
                            .append(stage.getStatus().name());
                    if (!clientView && stage.getQueueRole() != null) {
                        line.append(" · очередь ").append(stage.getQueueRole().name());
                    }
                    if (!clientView && stage.getAssigneeId() != null) {
                        line.append(" · исполнитель ").append(userNames.getOrDefault(
                                stage.getAssigneeId(), stage.getAssigneeId().toString()));
                    }
                    if (stage.getTakenAt() != null) {
                        line.append(" · взято ").append(date(stage.getTakenAt()));
                    }
                    if (stage.getFinishedAt() != null) {
                        line.append(" · завершено ").append(date(stage.getFinishedAt()));
                    }
                    if (!clientView && stage.getRequiredByRules() != null
                            && !stage.getRequiredByRules().isEmpty()) {
                        line.append(" · правила ").append(String.join(", ", stage.getRequiredByRules()));
                    }
                    writer.paragraph(line.toString());
                }
            }
            writer.blank();

            if (!clientView) {
                writer.heading("Решения");
                if (decisions.isEmpty()) {
                    writer.paragraph("Решений по согласованиям нет.");
                } else {
                    Map<UUID, RequestStage> stageById = new HashMap<>();
                    stages.forEach(stage -> stageById.put(stage.getId(), stage));
                    for (ApprovalDecision decision : decisions) {
                        RequestStage stage = stageById.get(decision.getStageId());
                        writer.paragraph((stage == null ? "этап" : stage.getType().name())
                                + " · " + decision.getDecision().name()
                                + " · " + userNames.getOrDefault(decision.getDecidedBy(), text(decision.getDecidedBy()))
                                + " · " + date(decision.getDecidedAt())
                                + (decision.getRejectReasonCode() == null ? ""
                                : " · причина " + decision.getRejectReasonCode())
                                + (decision.getComment() == null ? "" : " · " + decision.getComment())
                                + (decision.getSupersededAt() == null ? ""
                                : " · замещено " + date(decision.getSupersededAt())));
                    }
                }
                writer.blank();
            }

            writer.heading("Версии заявки");
            if (revisions.isEmpty()) {
                writer.paragraph("Ревизий нет.");
            } else {
                for (RequestRevision revision : revisions) {
                    writer.paragraph("Ревизия " + revision.getRevisionNo()
                            + " · " + revision.getReason().name()
                            + " · " + date(revision.getCreatedAt())
                            + " · " + mapSummary(revision.getParamsSnapshot()));
                }
            }
            writer.blank();

            if (!clientView) {
                writer.heading("SLA");
                if (timers.isEmpty()) {
                    writer.paragraph("Таймеры не создавались.");
                } else {
                    for (SlaTimer timer : timers) {
                        writer.paragraph(timer.getKind().name()
                                + " · " + timer.getStatus().name()
                                + " · норматив " + timer.getNormMinutes() + " мин"
                                + " · срок " + date(timer.getDueAt())
                                + " · нарушен " + date(timer.getBreachedAt()));
                    }
                }
                writer.blank();
            }

            writer.heading("Отмена");
            if (cancellations.isEmpty()) {
                writer.paragraph("Запросов на отмену нет.");
            } else {
                for (CancellationRequest cancellation : cancellations) {
                    writer.paragraph(cancellation.getInitiator().name()
                            + " · " + cancellation.getMethod().name()
                            + " · " + cancellation.getStatus().name()
                            + " · причина " + cancellation.getReasonCode()
                            + (cancellation.getCostAmount() == null ? ""
                            : " · затраты " + money(cancellation.getCostAmount()) + " руб.")
                            + " · " + date(cancellation.getRequestedAt()));
                }
            }
            writer.blank();

            writer.heading("История");
            if (history.isEmpty()) {
                writer.paragraph("Записей аудита нет.");
            } else {
                for (AuditLog entry : history) {
                    StringBuilder line = new StringBuilder()
                            .append(date(entry.getCreatedAt()))
                            .append(" · ").append(entry.getAction());
                    if (entry.getFromStatus() != null || entry.getToStatus() != null) {
                        line.append(" · ").append(text(entry.getFromStatus()))
                                .append(" → ").append(text(entry.getToStatus()));
                    }
                    if (!clientView) {
                        if (entry.getActorId() != null) {
                            line.append(" · ").append(userNames.getOrDefault(
                                    entry.getActorId(), text(entry.getActorId())));
                        }
                        if (entry.getComment() != null) {
                            line.append(" · ").append(entry.getComment());
                        }
                    }
                    writer.paragraph(line.toString());
                }
            }

            writer.close();
            document.save(file.toFile());
        } catch (IOException ex) {
            throw new IllegalStateException("Не удалось сформировать PDF-досье", ex);
        }
        return 1;
    }

    private Map<UUID, String> userNames(List<RequestStage> stages, List<ApprovalDecision> decisions,
                                        List<AuditLog> history, Request request) {
        Set<UUID> ids = new LinkedHashSet<>();
        stages.stream().map(RequestStage::getAssigneeId).filter(java.util.Objects::nonNull).forEach(ids::add);
        decisions.stream().map(ApprovalDecision::getDecidedBy).forEach(ids::add);
        history.stream().map(AuditLog::getActorId).filter(java.util.Objects::nonNull).forEach(ids::add);
        if (request.getManagerId() != null) {
            ids.add(request.getManagerId());
        }
        Map<UUID, String> names = new HashMap<>();
        for (AppUser user : userRepository.findAllById(ids)) {
            names.put(user.getId(), user.getFullName());
        }
        return names;
    }

    private static InputStream fontStream() {
        InputStream stream = PdfDossierWriter.class.getResourceAsStream(
                "/fonts/LiberationSans-Regular.ttf");
        if (stream == null) {
            throw new IllegalStateException("Не найден шрифт для PDF-досье");
        }
        return stream;
    }

    private static String mapSummary(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return "без изменений";
        }
        return map.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue())
                .reduce((left, right) -> left + ", " + right)
                .orElse("без изменений");
    }

    private static String date(OffsetDateTime value) {
        return value == null ? "—" : value.toString();
    }

    private static String money(BigDecimal value) {
        return value == null ? "—" : value.setScale(2, java.math.RoundingMode.UNNECESSARY).toPlainString();
    }

    private static String text(Object value) {
        return value == null ? "—" : String.valueOf(value);
    }

    /** Простой пагинатор: заголовки, абзацы с переносом и поля «метка: значение». */
    private static final class DocWriter implements AutoCloseable {

        private final PDDocument document;
        private final PDType0Font font;
        private PDPageContentStream stream;
        private float y;

        private DocWriter(PDDocument document, PDType0Font font) throws IOException {
            this.document = document;
            this.font = font;
            newPage();
        }

        private void newPage() throws IOException {
            if (stream != null) {
                stream.close();
            }
            PDPage page = new PDPage(PDRectangle.A4);
            document.addPage(page);
            stream = new PDPageContentStream(document, page);
            y = page.getMediaBox().getHeight() - MARGIN;
        }

        private void heading(String value) throws IOException {
            ensure(LINE_HEIGHT * 2);
            y -= 4;
            write(value, HEADING_SIZE);
            y -= 3;
        }

        private void paragraph(String value) throws IOException {
            for (String line : wrap(value, pageWidth() - 2 * MARGIN, BODY_SIZE)) {
                ensure(LINE_HEIGHT);
                write(line, BODY_SIZE);
            }
        }

        private void label(String name, String value) throws IOException {
            paragraph(name + ": " + (value == null || value.isBlank() ? "—" : value));
        }

        private void blank() throws IOException {
            ensure(LINE_HEIGHT);
            y -= LINE_HEIGHT / 2;
        }

        private void write(String value, float size) throws IOException {
            if (value == null || value.isEmpty()) {
                return;
            }
            stream.beginText();
            stream.setFont(font, size);
            stream.setNonStrokingColor(Color.BLACK);
            stream.newLineAtOffset(MARGIN, y);
            stream.showText(sanitize(value));
            stream.endText();
            y -= LINE_HEIGHT * (size / BODY_SIZE);
        }

        private void ensure(float needed) throws IOException {
            if (y - needed < MARGIN) {
                newPage();
            }
        }

        private List<String> wrap(String value, float maxWidth, float size) throws IOException {
            String normalized = value.replace('\r', ' ').replace('\n', ' ');
            List<String> lines = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            for (String word : normalized.split("\\s+")) {
                if (word.isEmpty()) {
                    continue;
                }
                String candidate = current.isEmpty() ? word : current + " " + word;
                if (width(candidate, size) <= maxWidth) {
                    current.setLength(0);
                    current.append(candidate);
                } else {
                    if (!current.isEmpty()) {
                        lines.add(current.toString());
                        current.setLength(0);
                    }
                    if (width(word, size) <= maxWidth) {
                        current.append(word);
                    } else {
                        for (String part : splitLongWord(word, maxWidth, size)) {
                            lines.add(part);
                        }
                    }
                }
            }
            if (!current.isEmpty()) {
                lines.add(current.toString());
            }
            return lines.isEmpty() ? List.of("") : lines;
        }

        private List<String> splitLongWord(String word, float maxWidth, float size) throws IOException {
            List<String> parts = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            for (int index = 0; index < word.length(); index++) {
                char ch = word.charAt(index);
                String candidate = current.toString() + ch;
                if (width(candidate, size) > maxWidth && !current.isEmpty()) {
                    parts.add(current.toString());
                    current.setLength(0);
                }
                current.append(ch);
            }
            if (!current.isEmpty()) {
                parts.add(current.toString());
            }
            return parts;
        }

        private float width(String value, float size) throws IOException {
            return font.getStringWidth(sanitize(value)) / 1000f * size;
        }

        private float pageWidth() {
            return PDRectangle.A4.getWidth();
        }

        private String sanitize(String value) {
            StringBuilder result = new StringBuilder(value.length());
            for (int index = 0; index < value.length(); ) {
                int codePoint = value.codePointAt(index);
                index += Character.charCount(codePoint);
                if (codePoint >= 32 && font.getCmapLookup().getGlyphId(codePoint) != 0) {
                    result.appendCodePoint(codePoint);
                } else {
                    result.append('?');
                }
            }
            return result.toString();
        }

        @Override
        public void close() throws IOException {
            if (stream != null) {
                stream.close();
            }
        }
    }
}
