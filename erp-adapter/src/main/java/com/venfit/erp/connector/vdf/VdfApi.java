package com.venfit.erp.connector.vdf;

import com.venfit.erp.ApiException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.PostExchange;
import tools.jackson.databind.JsonNode;

/** VDF 연동 gateway. 경로와 필드 이름은 ERP의 것을 그대로 쓴다. */
public interface VdfApi {

    String ODATA = "/sap/opu/odata/sap";
    String PRODUCT = "API_PRODUCT_SRV";
    String PROCUREMENT = "ZMOCK_PROCUREMENT_SRV";
    String PURCHASE_REQUEST = "API_PURCHASEREQ_PROCESS_SRV";

    @GetExchange(ODATA + "/{service}/{entity}")
    OData query(
            @PathVariable String service,
            @PathVariable String entity,
            @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer,
            @RequestParam(name = "$filter", required = false) String filter);

    default List<Map<String, Object>> read(
            String service, String entity, String bearer, String filter) {
        OData result = query(service, entity, bearer, filter);
        if (result == null) {
            throw ApiException.unavailable();
        }
        return result.rows();
    }

    /** VDF는 견적요청 머리를 번호로만 조회하게 한다. */
    @GetExchange(ODATA + "/API_RFQ_PROCESS_SRV/A_RequestForQuotation('{rfqNo}')")
    JsonNode rfq(
            @PathVariable String rfqNo, @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer);

    @GetExchange(ODATA + "/{service}")
    ResponseEntity<Void> fetchCsrf(
            @PathVariable String service,
            @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer,
            @RequestHeader("X-CSRF-Token") String fetch);

    @GetExchange("/api/mail")
    ResponseEntity<Void> fetchMailCsrf(
            @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer,
            @RequestHeader("X-CSRF-Token") String fetch);

    @PostExchange(url = "/api/mail/documents", contentType = "application/json")
    ResponseEntity<JsonNode> createMail(
            @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer,
            @RequestHeader("X-CSRF-Token") String csrf,
            @RequestBody byte[] body);

    @GetExchange("/api/mail/documents/{id}")
    JsonNode mailDocument(
            @PathVariable String id, @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer);

    @GetExchange("/api/mail/inbox")
    List<JsonNode> inbox(@RequestHeader(HttpHeaders.AUTHORIZATION) String bearer);

    @GetExchange("/api/mail/inbox/{id}")
    JsonNode inbound(
            @PathVariable String id, @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer);

    @PostExchange(url = "/api/mail/documents/{id}/{action}", contentType = "application/json")
    ResponseEntity<JsonNode> mailAction(
            @PathVariable String id,
            @PathVariable String action,
            @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer,
            @RequestHeader("X-CSRF-Token") String csrf,
            @RequestBody byte[] body);

    @PostExchange(
            url = ODATA + "/" + PURCHASE_REQUEST + "/A_PurchaseRequisitionHeader",
            contentType = "application/json")
    ResponseEntity<JsonNode> createPurchaseRequest(
            @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer,
            @RequestHeader("X-CSRF-Token") String csrf,
            @RequestBody byte[] body);

    /** {"d": {"results": [...]}} */
    record OData(Results d) {
        List<Map<String, Object>> rows() {
            if (d == null
                    || d.results() == null
                    || d.results().stream().anyMatch(Objects::isNull)) {
                throw ApiException.unavailable();
            }
            return d.results();
        }
    }

    record Results(List<Map<String, Object>> results) {}
}
