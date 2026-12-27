package com.venfit.backend.mirror;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.Page;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
class MirrorController {

    private final MirrorQueries queries;
    private final MirrorSyncRequests requests;

    MirrorController(MirrorQueries queries, MirrorSyncRequests requests) {
        this.queries = queries;
        this.requests = requests;
    }

    @GetMapping("/data/mirror/status")
    Data<MirrorQueries.Status> status() {
        return new Data<>(queries.status());
    }

    @GetMapping("/admin/mirror/syncs")
    Page<MirrorQueries.Run> syncs(
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) UUID cursor,
            @RequestParam(required = false) Integer limit) {
        return queries.syncs(from, to, status, cursor, limit);
    }

    @PostMapping("/admin/mirror/syncs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Data<MirrorSyncRequests.Accepted> request(
            @RequestHeader("Idempotency-Key") String key, @RequestBody Map<String, Object> body) {
        return new Data<>(requests.enqueue(key, body));
    }
}
