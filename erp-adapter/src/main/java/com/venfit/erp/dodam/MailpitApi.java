package com.venfit.erp.dodam;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.service.annotation.GetExchange;
import tools.jackson.databind.JsonNode;

interface MailpitApi {

    @GetExchange("/api/v1/messages")
    JsonNode messages(@RequestParam int start, @RequestParam int limit);

    @GetExchange("/api/v1/search")
    JsonNode search(@RequestParam String query, @RequestParam int start, @RequestParam int limit);

    @GetExchange("/api/v1/message/{id}")
    JsonNode message(@PathVariable String id);

    @GetExchange("/api/v1/message/{id}/headers")
    JsonNode headers(@PathVariable String id);

    @GetExchange("/api/v1/message/{id}/raw")
    byte[] raw(@PathVariable String id);
}
