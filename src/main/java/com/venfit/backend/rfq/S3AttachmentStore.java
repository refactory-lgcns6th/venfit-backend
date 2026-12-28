package com.venfit.backend.rfq;

import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/** 고객사 전용 문서 버킷 */
class S3AttachmentStore implements AttachmentStore {

    private static final Duration LINK_LIFE = Duration.ofMinutes(5);

    private final S3Client s3;
    private final S3Presigner presigner;
    private final String bucket;

    S3AttachmentStore(S3Client s3, S3Presigner presigner, String bucket) {
        this.s3 = s3;
        this.presigner = presigner;
        this.bucket = bucket;
    }

    @Override
    public void save(String key, byte[] content) {
        s3.putObject(r -> r.bucket(bucket).key(key), RequestBody.fromBytes(content));
    }

    @Override
    public byte[] read(String key) {
        try {
            return s3.getObjectAsBytes(r -> r.bucket(bucket).key(key)).asByteArray();
        } catch (NoSuchKeyException e) {
            throw RfqLines.notFound();
        }
    }

    @Override
    public Optional<URI> link(String key, String contentType, String contentDisposition) {
        return Optional.of(
                URI.create(
                        presigner
                                .presignGetObject(p ->
                                        p.signatureDuration(LINK_LIFE)
                                                .getObjectRequest(r ->
                                                        r.bucket(bucket)
                                                                .key(key)
                                                                .responseContentType(contentType)
                                                                .responseContentDisposition(
                                                                        contentDisposition)
                                                                .responseCacheControl("no-store")))
                                .url()
                                .toString()));
    }
}
