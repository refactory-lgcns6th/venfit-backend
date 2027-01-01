package com.venfit.backend.vendor;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import jakarta.validation.Valid;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 업체 조회와 평가 저장 도구 API. */
@RestController
@RequestMapping("/tools/v1")
class VendorToolController {

    private final VendorCandidates candidates;
    private final TradeHistory trades;
    private final Evaluations evaluations;
    private final VendorFacts facts;
    private final Observations observations;
    private final MetadataCollections collections;

    VendorToolController(
            VendorCandidates candidates,
            TradeHistory trades,
            Evaluations evaluations,
            VendorFacts facts,
            Observations observations,
            MetadataCollections collections) {
        this.candidates = candidates;
        this.trades = trades;
        this.evaluations = evaluations;
        this.facts = facts;
        this.observations = observations;
        this.collections = collections;
    }

    /** T-07 */
    @ToolCallers(value = Agent.RECOMMENDATION, systemTasks = "VENDOR_RECOMMEND")
    @PostMapping("/vendors/candidates")
    Data<VendorCandidates.Found> candidates(
            @RequestHeader("X-Pr-Line-Id") UUID lineId,
            @RequestBody @Valid VendorCandidates.Search body) {
        return new Data<>(candidates.find(lineId, body));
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

    /** T-09 */
    @ToolCallers(
            value = {Agent.BUYER, Agent.RECOMMENDATION, Agent.METADATA, Agent.HANDOFF},
            systemTasks = "VENDOR_RECOMMEND")
    @GetMapping("/vendors/{vendorId}/meta")
    Data<VendorFacts.Values> meta(
            @RequestHeader("X-Pr-Line-Id") UUID lineId,
            @PathVariable long vendorId,
            @RequestParam(required = false) List<String> metaCodes,
            @RequestParam(required = false) String productModelRef,
            @RequestParam(required = false) String siteRef) {
        return new Data<>(facts.find(lineId, vendorId, metaCodes, productModelRef, siteRef));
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

    /** T-13 */
    @ToolCallers(value = Agent.RECOMMENDATION, systemTasks = "VENDOR_RECOMMEND")
    @PutMapping("/eval-runs/{evalRunId}/vendors/{vendorId}")
    Data<Evaluations.Saved> saveEvaluation(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestHeader("X-Pr-Line-Id") UUID lineId,
            @PathVariable UUID evalRunId,
            @PathVariable long vendorId,
            @RequestBody Evaluations.Evaluation evaluation) {
        return new Data<>(evaluations.save(run, lineId, evalRunId, vendorId, evaluation));
    }

    /** T-30 */
    @ToolCallers(value = Agent.METADATA, systemTasks = "VENDOR_RECOMMEND")
    @PostMapping("/vendors/{vendorId}/observations")
    Data<Observations.Saved> saveObservation(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestHeader("X-Pr-Line-Id") UUID lineId,
            @RequestHeader("Idempotency-Key") String key,
            @PathVariable long vendorId,
            @RequestBody Observations.Observation observation) {
        return new Data<>(observations.save(run, lineId, vendorId, key, observation));
    }
}
