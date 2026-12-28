package com.venfit.backend.purchase;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.erpclient.ErpClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;

/** 요청자의 ERP 품목 조회 도구. 후보만 돌려주고 저장하지 않는다. */
@RestController
class ItemToolController {

    private final ErpClient erp;

    private final Access access;

    ItemToolController(ErpClient erp, Access access) {
        this.erp = erp;
        this.access = access;
    }

    /** T-02. 조회 실패를 후보 없음(NONE)으로 답하지 않는다. 검색 조건이 하나도 없으면 어댑터가 VALIDATION_FAILED로 거절한다. */
    @ToolCallers(value = Agent.INTAKE, role = Role.REQUESTER)
    @GetMapping("/tools/v1/erp/items")
    Data<ErpClient.Items> items(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String spec,
            @RequestParam(required = false) String model,
            @RequestParam(required = false) String code) {
        try {
            var found = erp.items(access.erpToken(run), name, spec, model, code);
            if (found == null || found.data() == null || found.data().result() == null) {
                throw unavailable();
            }
            return found;
        } catch (ApiException e) {
            // 어댑터의 404는 우리 쪽 대상이 없다는 뜻이 아니다
            throw e.code() == ErrorCode.NOT_FOUND ? unavailable() : e;
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    private static ApiException unavailable() {
        return new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 품목을 확인하지 못했습니다.");
    }
}
