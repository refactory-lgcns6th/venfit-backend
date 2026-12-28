package com.venfit.backend.rfq;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Optional;

/** 노트북과 시험용. 파드에서 쓰면 다른 파드에서 보이지 않고 재시작하면 사라진다. */
class FolderAttachmentStore implements AttachmentStore {

    private final Path dir;

    FolderAttachmentStore(Path dir) {
        this.dir = dir;
    }

    @Override
    public void save(String key, byte[] content) {
        try {
            Files.createDirectories(dir);
            Files.write(dir.resolve(key), content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public byte[] read(String key) {
        try {
            return Files.readAllBytes(dir.resolve(key));
        } catch (NoSuchFileException e) {
            throw RfqLines.notFound();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public Optional<URI> link(String key, String contentType, String contentDisposition) {
        return Optional.empty();
    }
}
