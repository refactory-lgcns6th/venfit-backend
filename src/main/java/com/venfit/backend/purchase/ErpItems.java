package com.venfit.backend.purchase;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.erpclient.ErpClient;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

/** 요청자의 토큰으로 하는 ERP 품목 조회(A-01). 조회 실패를 후보 없음으로 답하지 않는다. */
@Component
class ErpItems {

    private final ErpClient erp;

    ErpItems(ErpClient erp) {
        this.erp = erp;
    }

    /** 고른 품목코드의 품목 하나. */
    ErpClient.Item selected(String token, String code) {
        var items = consistent(find(token, null, null, null, code).data());
        if (items.stream().anyMatch(item -> !code.equals(item.itemCode()))) {
            throw unavailable();
        }
        if (items.isEmpty()) {
            throw new ApiException(ErrorCode.ITEM_NOT_FOUND, "ERP 품목을 다시 선택해 주세요.");
        }
        if (items.size() > 1) {
            throw new ApiException(
                    ErrorCode.ITEM_AMBIGUOUS, "일치하는 ERP 품목이 여러 건입니다. 품목을 다시 선택해 주세요.");
        }
        return items.getFirst();
    }

    /**
     * ERP에 없는 품목인지 확인한다. 저장된 규격은 이름·값·단위로 나뉘어 ERP의 규격 글자와 맞지 않을 수 있어, 있는 품목을 미등록으로 보지 않게 품목명으로만
     * 찾는다. 요청자가 후보를 확인하고 해당 품목이 없다고 고른 때에도 조회는 성공해야 한다.
     */
    void requireUnregistered(String token, String itemName, boolean candidatesChecked) {
        var found = consistent(find(token, itemName, null, null, null).data());
        if (!candidatesChecked && !found.isEmpty()) {
            throw new ApiException(ErrorCode.ITEM_AMBIGUOUS, "ERP에 비슷한 품목이 있습니다. 품목을 다시 선택해 주세요.");
        }
    }

    /** 결과 구분과 품목 수가 맞지 않는 응답은 조회 실패로 본다. */
    private static List<ErpClient.Item> consistent(ErpClient.Items data) {
        var items = data.items();
        if (items == null || items.stream().anyMatch(Objects::isNull)) {
            throw unavailable();
        }
        String expected = items.isEmpty() ? "NONE" : items.size() == 1 ? "SINGLE" : "MULTIPLE";
        if (!expected.equals(data.result())) {
            throw unavailable();
        }
        return items;
    }

    Data<ErpClient.Items> find(String token, String name, String spec, String model, String code) {
        try {
            var found = erp.items(token, name, spec, model, code);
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
