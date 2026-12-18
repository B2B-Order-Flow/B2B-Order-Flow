package com.b2borderflow.core.archive;

import com.b2borderflow.core.company.Company;
import com.b2borderflow.core.company.CompanyRepository;
import com.b2borderflow.core.error.ApiException;
import com.b2borderflow.core.error.ErrorCode;
import com.b2borderflow.core.request.Request;
import com.b2borderflow.core.security.CurrentUser;
import com.b2borderflow.core.user.AppUser;
import com.b2borderflow.core.user.AppUserRepository;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * CSV-выгрузка списка заявок: UTF-8 с BOM и разделителем {@code ;}, чтобы Excel
 * открывал файл без шагов импорта (docs/system/archive-export.md, 6.5).
 * Клиент не получает исполнителей и внутренние поля.
 */
@Component
public class CsvExportWriter {

    private static final int PAGE_SIZE = 500;
    private static final String SEPARATOR = ";";

    private final ArchiveService archiveService;
    private final CompanyRepository companyRepository;
    private final AppUserRepository userRepository;
    private final int maxRows;

    public CsvExportWriter(ArchiveService archiveService,
                           CompanyRepository companyRepository,
                           AppUserRepository userRepository,
                           @Value("${app.exports.max-rows:50000}") int maxRows) {
        this.archiveService = archiveService;
        this.companyRepository = companyRepository;
        this.userRepository = userRepository;
        this.maxRows = maxRows;
    }

    /**
     * Пишет строки курсором и возвращает фактическое число строк (без заголовка).
     * Имена компаний и менеджеров подгружаются пачками по {@link #PAGE_SIZE},
     * но выборка из БД не буферизуется целиком.
     */
    public int write(ExportJob job, CurrentUser user, Path file) {
        ArchiveFilter filter = ArchiveFilter.fromMap(job.getFilters());
        boolean clientView = user.activeRole().isClientRole();
        int[] written = {0};
        List<Request> batch = new ArrayList<>(PAGE_SIZE);
        try (BufferedWriter writer = new BufferedWriter(
                new OutputStreamWriter(Files.newOutputStream(file), StandardCharsets.UTF_8))) {
            writer.write('\uFEFF');
            writer.write(header(clientView));
            writer.newLine();

            archiveService.stream(user, filter, request -> {
                // Данные могли измениться после постановки задания: лимит
                // проверяем ещё раз по фактически выгружаемым строкам.
                if (written[0] >= maxRows) {
                    throw new ApiException(ErrorCode.EXPORT_TOO_LARGE,
                            "Фильтры слишком широкие: строк больше лимита " + maxRows);
                }
                written[0]++;
                batch.add(request);
                if (batch.size() == PAGE_SIZE) {
                    try {
                        flush(batch, writer, clientView);
                    } catch (IOException ex) {
                        throw new UncheckedIOException("Не удалось записать CSV-выгрузку", ex);
                    }
                    batch.clear();
                }
            });
            if (!batch.isEmpty()) {
                flush(batch, writer, clientView);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Не удалось записать CSV-выгрузку", ex);
        }
        return written[0];
    }

    private void flush(List<Request> requests, BufferedWriter writer, boolean clientView)
            throws IOException {
        Map<UUID, String> companyNames = companyNames(requests);
        Map<UUID, String> managerNames = clientView ? Map.of() : managerNames(requests);
        for (Request request : requests) {
            writer.write(row(request, companyNames, managerNames, clientView));
            writer.newLine();
        }
    }

    private static String header(boolean clientView) {
        List<String> columns = new java.util.ArrayList<>(List.of(
                "number", "status", "companyName", "address", "requestClass", "segment",
                "techResult", "commitmentLevel", "createdAt", "submittedAt", "closedAt",
                "desiredDate", "requestedSpeedMbps", "contractNumber", "capex"));
        if (!clientView) {
            columns.add("managerName");
        }
        return String.join(SEPARATOR, columns);
    }

    private static String row(Request request, Map<UUID, String> companyNames,
                              Map<UUID, String> managerNames, boolean clientView) {
        List<String> values = new java.util.ArrayList<>(List.of(
                text(request.getNumber()),
                text(request.getStatus()),
                text(companyNames.get(request.getCompanyId())),
                text(request.getAddress()),
                text(request.getRequestClass()),
                text(request.getSegment()),
                text(request.getTechResult()),
                text(request.getCommitmentLevel()),
                text(request.getCreatedAt()),
                text(request.getSubmittedAt()),
                text(request.getClosedAt()),
                text(request.getDesiredDate()),
                text(request.getRequestedSpeedMbps()),
                text(request.getContractNumber()),
                money(request.getCapex())));
        if (!clientView) {
            values.add(text(managerNames.get(request.getManagerId())));
        }
        return values.stream().map(CsvExportWriter::escape).collect(java.util.stream.Collectors.joining(SEPARATOR));
    }

    private Map<UUID, String> companyNames(List<Request> requests) {
        List<UUID> ids = requests.stream().map(Request::getCompanyId).distinct().toList();
        Map<UUID, String> names = new HashMap<>();
        for (Company company : companyRepository.findAllById(ids)) {
            names.put(company.getId(), company.getName());
        }
        return names;
    }

    private Map<UUID, String> managerNames(List<Request> requests) {
        List<UUID> ids = requests.stream()
                .map(Request::getManagerId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        Map<UUID, String> names = new HashMap<>();
        for (AppUser user : userRepository.findAllById(ids)) {
            names.put(user.getId(), user.getFullName());
        }
        return names;
    }

    private static String money(BigDecimal value) {
        return value == null ? "" : value.setScale(2, java.math.RoundingMode.UNNECESSARY).toPlainString();
    }

    private static String text(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof OffsetDateTime time) {
            return time.toString();
        }
        return String.valueOf(value);
    }

    private static String escape(String value) {
        if (value.isEmpty()) {
            return "";
        }
        if (value.indexOf(SEPARATOR.charAt(0)) >= 0 || value.indexOf('"') >= 0
                || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            return '"' + value.replace("\"", "\"\"") + '"';
        }
        return value;
    }
}
