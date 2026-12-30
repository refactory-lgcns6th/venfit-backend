package com.venfit.backend.vendor;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import jakarta.validation.Valid;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 업체 조회 도구 API. */
@RestController
@RequestMapping("/tools/v1")
class VendorToolController {

    private final TradeHistory trades;
    private final MetadataCollections collections;

    VendorToolController(TradeHistory trades, MetadataCollections collections) {
        this.trades = trades;
        this.collections = collections;
    }

    /** T-08 */
    @ToolCallers(
            value = {Agent.BUYER, Agent.RECOMMENDATION, Agent.NEGOTIATION, Agent.METADATA},
            systemTasks = "VENDOR_RECOMMEND")
    @GetMapping("/erp/suppliers/{businessRegNo}/transactions")
    Data<TradeHistory.ToolHistory> transactions(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestHeader("X-Pr-Line-Id") UUID lineId,
            @PathVariable String businessRegNo,
            @RequestParam(required = false) String itemCode,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to) {
        return new Data<>(trades.forAgent(run, lineId, businessRegNo, itemCode, from, to));
    }

    /** T-10 */
    @ToolCallers(value = Agent.RECOMMENDATION, systemTasks = "VENDOR_RECOMMEND")
    @PostMapping("/metadata/collect")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Data<MetadataCollections.Collection> collect(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestHeader("X-Pr-Line-Id") UUID lineId,
            @RequestHeader("Idempotency-Key") String key,
            @RequestBody @Valid MetadataCollections.CollectRequest body) {
        return new Data<>(collections.collect(run, lineId, key, body));
    }
}
