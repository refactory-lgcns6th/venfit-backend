package com.venfit.erp.connector.dodam;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.service.annotation.PostExchange;
import tools.jackson.databind.JsonNode;

interface DodamQuoteApi {

    @PostExchange(
            url = "/erp/purchase/sites/{site}/approval-requests/{no}/quotes",
            contentType = "application/json")
    ResponseEntity<JsonNode> submit(
            @PathVariable String site,
            @PathVariable String no,
            @RequestHeader(HttpHeaders.AUTHORIZATION) String bearer,
            @RequestBody byte[] body);
}
