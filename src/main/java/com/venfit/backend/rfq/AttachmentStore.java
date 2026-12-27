package com.venfit.backend.rfq;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 메일 원문 파일. 이름은 우리가 만든 키만 쓴다. */
@Component
class AttachmentStore {

    // shortcut: 파드의 폴더라 다른 파드에서 보이지 않고 재시작하면 사라진다. 배포 전에 고객사 전용 S3로 바꾼다.
    private final Path dir;

    AttachmentStore(@Value("${venfit.files.dir:/tmp/venfit}") Path dir) {
        this.dir = dir;
    }

    /** 받은 메일의 키. raw_doc의 document_key와 storage_ref로 쓴다. */
    static String key(String mailboxId, String messageId) {
        return "mail-"
                + Hashes.sha256((mailboxId + "/" + messageId).getBytes(StandardCharsets.UTF_8));
    }

    /** 같은 키는 같은 파일에 덮어쓴다. */
    void save(String key, byte[] content) {
        try {
            Files.createDirectories(dir);
            Files.write(dir.resolve(key), content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    byte[] read(String key) {
        try {
            return Files.readAllBytes(dir.resolve(key));
        } catch (NoSuchFileException e) {
            throw RfqLines.notFound();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
