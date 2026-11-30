package com.b2borderflow.core.request;

import com.b2borderflow.core.api.ContractApi;
import com.b2borderflow.core.api.model.ContractChangeRequestPayload;
import com.b2borderflow.core.api.model.DefectClaimPayload;
import com.b2borderflow.core.api.model.RequestView;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** HTTP-слой договора и приёмки недели 3 (T12, T17). */
@RestController
public class ContractController implements ContractApi {

    private final ContractService contractService;

    public ContractController(ContractService contractService) {
        this.contractService = contractService;
    }

    @Override
    public ResponseEntity<RequestView> requestContractChange(UUID requestId,
                                                             ContractChangeRequestPayload payload) {
        return ResponseEntity.ok(contractService.requestContractChange(requestId, payload));
    }

    @Override
    public ResponseEntity<RequestView> fileDefectClaim(UUID requestId, DefectClaimPayload payload) {
        return ResponseEntity.ok(contractService.fileDefectClaim(requestId, payload));
    }
}
