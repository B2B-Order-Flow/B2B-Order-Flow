package com.b2borderflow.core.company;

import com.b2borderflow.core.api.CompanyMembersApi;
import com.b2borderflow.core.api.model.AddCompanyMemberRequest;
import com.b2borderflow.core.api.model.CompanyMemberList;
import com.b2borderflow.core.api.model.CompanyMemberView;
import com.b2borderflow.core.api.model.UpdateCompanyMemberRolesRequest;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** HTTP-слой управления сотрудниками компании-клиента. */
@RestController
public class CompanyMemberController implements CompanyMembersApi {

    private final CompanyMemberService memberService;

    public CompanyMemberController(CompanyMemberService memberService) {
        this.memberService = memberService;
    }

    @Override
    public ResponseEntity<CompanyMemberList> listCompanyMembers(UUID companyId) {
        return ResponseEntity.ok(memberService.list(companyId));
    }

    @Override
    public ResponseEntity<CompanyMemberView> addCompanyMember(UUID companyId,
                                                              AddCompanyMemberRequest addCompanyMemberRequest) {
        CompanyMemberView view = memberService.add(companyId, addCompanyMemberRequest);
        return ResponseEntity
                .created(URI.create("/internal/v1/companies/" + companyId
                        + "/members/" + view.getUserId()))
                .body(view);
    }

    @Override
    public ResponseEntity<CompanyMemberView> updateCompanyMemberRoles(
            UUID companyId, UUID userId, UpdateCompanyMemberRolesRequest updateCompanyMemberRolesRequest) {
        return ResponseEntity.ok(
                memberService.updateRoles(companyId, userId, updateCompanyMemberRolesRequest));
    }

    @Override
    public ResponseEntity<Void> removeCompanyMember(UUID companyId, UUID userId) {
        memberService.remove(companyId, userId);
        return ResponseEntity.noContent().build();
    }
}
