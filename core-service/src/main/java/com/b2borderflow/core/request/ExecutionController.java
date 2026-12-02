package com.b2borderflow.core.request;

import com.b2borderflow.core.api.ExecutionApi;
import com.b2borderflow.core.api.model.StageProblemPayload;
import com.b2borderflow.core.api.model.StageView;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** HTTP-слой проблем на объекте (T15, EC-11, EC-22). */
@RestController
public class ExecutionController implements ExecutionApi {

    private final ExecutionService executionService;

    public ExecutionController(ExecutionService executionService) {
        this.executionService = executionService;
    }

    @Override
    public ResponseEntity<StageView> reportStageProblem(UUID stageId, StageProblemPayload payload) {
        return ResponseEntity.ok(executionService.reportProblem(stageId, payload));
    }
}
