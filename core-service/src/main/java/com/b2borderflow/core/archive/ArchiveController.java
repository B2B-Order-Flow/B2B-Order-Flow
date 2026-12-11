package com.b2borderflow.core.archive;

import com.b2borderflow.core.api.ArchiveApi;
import com.b2borderflow.core.api.model.ExportJobView;
import com.b2borderflow.core.api.model.ExportRequestPayload;
import com.b2borderflow.core.api.model.RequestPage;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** HTTP-слой архива и экспорта: только вызовы сервисов. */
@RestController
public class ArchiveController implements ArchiveApi {

    private final ArchiveService archiveService;
    private final ExportService exportService;

    public ArchiveController(ArchiveService archiveService, ExportService exportService) {
        this.archiveService = archiveService;
        this.exportService = exportService;
    }

    @Override
    public ResponseEntity<RequestPage> listArchivedRequests(
            List<com.b2borderflow.core.api.model.RequestStatus> status,
            LocalDate closedFrom, LocalDate closedTo, List<String> segment,
            Integer page, Integer size, String sort) {
        return ResponseEntity.ok(archiveService.list(status, segment, closedFrom, closedTo,
                page, size, sort));
    }

    @Override
    public ResponseEntity<ExportJobView> createRequestsExport(ExportRequestPayload payload) {
        return ResponseEntity.accepted().body(exportService.create(payload));
    }

    @Override
    public ResponseEntity<ExportJobView> getRequestsExport(UUID exportId) {
        return ResponseEntity.ok(exportService.get(exportId));
    }

    /**
     * Одноразовое скачивание результата. Отдельной операции в контракте недели 3
     * нет: ссылка формируется ядром, а публичный маршрут шлюза добавляется вместе
     * с UI архива. Токен привязан к автору задания.
     */
    @GetMapping("/internal/v1/exports/{exportId}/download")
    public ResponseEntity<Resource> download(@PathVariable("exportId") UUID exportId,
                                             @RequestParam("token") String token) {
        ExportService.Download download = exportService.download(exportId, token);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(download.contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(download.fileName()).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(new FileSystemResource(download.path()));
    }
}
