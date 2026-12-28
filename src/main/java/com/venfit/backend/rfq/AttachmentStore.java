package com.venfit.backend.rfq;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/** 메일 원문과 첨부 파일. 이름은 우리가 만든 키만 쓴다. */
interface AttachmentStore {

    /** 받은 메일의 키. raw_doc의 document_key와 storage_ref로 쓴다. */
    static String key(String mailboxId, String messageId) {
        return "mail-"
                + Hashes.sha256((mailboxId + "/" + messageId).getBytes(StandardCharsets.UTF_8));
    }

    /** 같은 키는 같은 파일에 덮어쓴다. */
    void save(String key, byte[] content);

    byte[] read(String key);

    /** 브라우저가 바로 받을 주소. 폴더에 저장하면 비어 있어 백엔드가 직접 내려준다. 주소만 알면 열리므로 로그에 남기지 않는다. */
    Optional<URI> link(String key, String contentType, String contentDisposition);
}
