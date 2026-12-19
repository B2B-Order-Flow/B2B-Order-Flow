package com.b2borderflow.core.request;

import com.b2borderflow.core.api.FollowUpApi;
import com.b2borderflow.core.api.model.RequestView;
import com.b2borderflow.core.api.model.VersionedAction;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** HTTP-слой новой заявки на основе отклонённой. */
@RestController
public class FollowUpController implements FollowUpApi {

    private final FollowUpService followUpService;

    public FollowUpController(FollowUpService followUpService) {
        this.followUpService = followUpService;
    }

    @Override
    public ResponseEntity<RequestView> createRequestFromRejected(
            UUID requestId, VersionedAction versionedAction) {
        RequestView view = followUpService.createFromRejected(requestId, versionedAction.getVersion());
        return ResponseEntity.created(URI.create("/internal/v1/requests/" + view.getId())).body(view);
    }
}
