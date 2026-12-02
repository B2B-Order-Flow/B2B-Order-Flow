package com.b2borderflow.core.request;

import com.b2borderflow.core.api.model.RequestRevisionPage;
import com.b2borderflow.core.api.model.RequestView;
import com.b2borderflow.core.api.model.RouteView;
import com.b2borderflow.core.api.model.VersionedAction;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * HTTP-слой доработки (T09b, T10, T12).
 *
 * <p>PATCH данных сознательно принимает {@link JsonNode}, а не сгенерированную
 * DTO: merge-patch различает «поле пропущено» и «передан явный null», а
 * сгенерированная модель без {@code JsonNullable} это различие теряет
 * (docs/system/api-contract.md, 10.8).</p>
 */
@RestController
public class ReworkController {

    private final ReworkService reworkService;

    public ReworkController(ReworkService reworkService) {
        this.reworkService = reworkService;
    }

    @PatchMapping(path = "/internal/v1/requests/{requestId}/data",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = {MediaType.APPLICATION_JSON_VALUE, "application/problem+json"})
    public ResponseEntity<RequestView> updateRequestData(@PathVariable("requestId") UUID requestId,
                                                         @RequestBody JsonNode body) {
        return ResponseEntity.ok(reworkService.updateData(requestId, body));
    }

    @PostMapping(path = "/internal/v1/requests/{requestId}/resubmit",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = {MediaType.APPLICATION_JSON_VALUE, "application/problem+json"})
    public ResponseEntity<RequestView> resubmitRequest(@PathVariable("requestId") UUID requestId,
                                                       @RequestBody VersionedAction action) {
        return ResponseEntity.ok(reworkService.resubmit(requestId, action.getVersion()));
    }

    @GetMapping(path = "/internal/v1/requests/{requestId}/revisions",
            produces = {MediaType.APPLICATION_JSON_VALUE, "application/problem+json"})
    public ResponseEntity<RequestRevisionPage> listRequestRevisions(
            @PathVariable("requestId") UUID requestId,
            @RequestParam(value = "page", required = false, defaultValue = "0") Integer page,
            @RequestParam(value = "size", required = false, defaultValue = "20") Integer size) {
        return ResponseEntity.ok(reworkService.revisions(requestId, page, size));
    }

    @GetMapping(path = "/internal/v1/requests/{requestId}/route",
            produces = {MediaType.APPLICATION_JSON_VALUE, "application/problem+json"})
    public ResponseEntity<RouteView> getRequestRoute(@PathVariable("requestId") UUID requestId) {
        return ResponseEntity.ok(reworkService.route(requestId));
    }
}
