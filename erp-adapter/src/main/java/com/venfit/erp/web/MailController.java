package com.venfit.erp.web;

import static com.venfit.erp.port.ContractValues.requireToken;
import static com.venfit.erp.port.ContractValues.validateKey;
import static com.venfit.erp.port.ContractValues.validateMailboxId;

import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import com.venfit.erp.port.ConnectorRegistry;
import com.venfit.erp.port.ErpModels.Inbox;
import com.venfit.erp.port.ErpModels.MailResult;
import com.venfit.erp.port.ErpModels.MailSend;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class MailController {

    private final ConnectorRegistry registry;
    private final String mailboxId;

    MailController(
            ConnectorRegistry registry, @Value("${venfit.mail.mailbox-id}") String mailboxId) {
        this.registry = registry;
        this.mailboxId = validateMailboxId(mailboxId);
    }

    @PostMapping("/mail/v1/messages")
    Data<MailResult> send(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody MailSend request) {
        String rawToken = requireToken(token);
        validateKey(key);
        requireMailbox(request.mailboxId());
        return new Data<>(registry.mail().send(rawToken, key, request));
    }

    @GetMapping("/mail/v1/messages/{messageId}")
    Data<MailResult> status(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @PathVariable String messageId) {
        String rawToken = requireToken(token);
        return new Data<>(registry.mail().status(rawToken, messageId));
    }

    @GetMapping("/mail/v1/mailboxes/{mailboxId}/messages")
    Data<Inbox> inbox(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @PathVariable String mailboxId,
            @RequestParam(required = false) String since) {
        String rawToken = requireToken(token);
        requireMailbox(mailboxId);
        return new Data<>(registry.mail().inbox(rawToken, mailboxId, since));
    }

    @GetMapping(value = "/mail/v1/messages/{messageId}/raw", produces = "message/rfc822")
    ResponseEntity<byte[]> raw(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @PathVariable String messageId) {
        String rawToken = requireToken(token);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("message/rfc822"))
                .body(registry.mail().raw(rawToken, messageId));
    }

    private void requireMailbox(String requested) {
        if (!mailboxId.equals(validateMailboxId(requested))) {
            throw new ApiException(404, "NOT_FOUND", "메일함을 찾을 수 없습니다.");
        }
    }
}
