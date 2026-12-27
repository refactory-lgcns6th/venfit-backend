package com.venfit.erp.connector.dodam;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.PostExchange;
import tools.jackson.databind.JsonNode;

/** 도담 연동 gateway. 경로와 필드 이름은 ERP의 것을 그대로 쓴다. */
public interface DodamApi {

    @GetExchange("/erp/master/sites/{site}/items")
    List<Map<String, Object>> items(
            @PathVariable String site, @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer);

    @GetExchange("/erp/master/sites/{site}/vendors")
    List<Map<String, Object>> vendors(
            @PathVariable String site, @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer);

    @GetExchange("/erp/purchase/sites/{site}/purchase-history")
    List<Map<String, Object>> purchaseHistory(
            @PathVariable String site,
            @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer,
            @RequestParam(name = "vendor", required = false) String vendor,
            @RequestParam(name = "item", required = false) String item);

    @PostExchange(
            url = "/erp/purchase/sites/{site}/approval-requests",
            contentType = "application/json")
    ResponseEntity<JsonNode> createApprovalRequest(
            @PathVariable String site,
            @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer,
            @RequestBody byte[] body);

    @GetExchange("/erp/purchase/sites/{site}/approval-requests")
    List<JsonNode> listApprovalRequests(
            @PathVariable String site,
            @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer,
            @RequestParam(name = "interface_key", required = false) String interfaceKey);

    @GetExchange("/erp/purchase/sites/{site}/approval-requests/{no}")
    JsonNode approvalRequest(
            @PathVariable String site,
            @PathVariable String no,
            @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer);

    @GetExchange("/erp/purchase/sites/{site}/integration-documents/quote/{externalRef}")
    JsonNode quoteReceipt(
            @PathVariable String site,
            @PathVariable String externalRef,
            @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer);

    @GetExchange("/erp/purchase/sites/{site}/purchase-orders")
    List<JsonNode> purchaseOrders(
            @PathVariable String site, @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer);

    @GetExchange("/erp/receiving/sites/{site}/receipts")
    List<JsonNode> receipts(
            @PathVariable String site, @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer);
}
