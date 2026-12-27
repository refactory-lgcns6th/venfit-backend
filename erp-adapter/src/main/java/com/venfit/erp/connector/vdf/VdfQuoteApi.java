package com.venfit.erp.connector.vdf;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.PostExchange;
import tools.jackson.databind.JsonNode;

interface VdfQuoteApi {

    String SERVICE = VdfApi.ODATA + "/" + VdfApi.PROCUREMENT;

    @GetExchange(SERVICE)
    ResponseEntity<Void> fetchCsrf(
            @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer,
            @RequestHeader("X-CSRF-Token") String fetch);

    @PostExchange(
            url = SERVICE + "/SupplierQuotationS4Request_In",
            contentType = "application/json")
    ResponseEntity<JsonNode> submit(
            @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer,
            @RequestHeader("X-CSRF-Token") String csrf,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String revision,
            @RequestBody byte[] body);
}
