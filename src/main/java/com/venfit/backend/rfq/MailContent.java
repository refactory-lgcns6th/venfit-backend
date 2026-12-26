package com.venfit.backend.rfq;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;

/** draft_version.content. 키 순서를 고정해 저장 뒤에 다시 계산해도 해시가 같다. */
@JsonPropertyOrder({"to", "subject", "body", "attachments"})
record MailContent(List<String> to, String subject, String body, List<Object> attachments) {

    String hash(JsonMapper json) {
        return Hashes.sha256(json.writeValueAsString(this).getBytes(StandardCharsets.UTF_8));
    }
}
