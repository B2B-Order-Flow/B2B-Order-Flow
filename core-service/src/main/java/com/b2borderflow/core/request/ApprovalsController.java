package com.b2borderflow.core.request;

import com.b2borderflow.core.api.ApprovalsApi;
import com.b2borderflow.core.api.model.StageDecisionPayload;
import com.b2borderflow.core.api.model.StageReturnPayload;
import com.b2borderflow.core.api.model.StageView;
import com.b2borderflow.core.approval.ApprovalService;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** HTTP-слой решений согласующих (T08, T09, T11) и возврата с ТВ (T09b). */
@RestController
public class ApprovalsController implements ApprovalsApi {

    private final ApprovalService approvalService;

    public ApprovalsController(ApprovalService approvalService) {
        this.approvalService = approvalService;
    }

    @Override
    public ResponseEntity<StageView> decideStage(UUID stageId, StageDecisionPayload payload) {
        return ResponseEntity.ok(approvalService.decide(stageId, payload));
    }

    @Override
    public ResponseEntity<StageView> returnStageToRework(UUID stageId, StageReturnPayload payload) {
        return ResponseEntity.ok(approvalService.returnToRework(stageId, payload));
    }
}
