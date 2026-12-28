package com.venfit.backend.rfq;

import java.nio.file.Path;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

@Configuration(proxyBeanMethods = false)
class AttachmentStoreConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AttachmentStoreConfiguration.class);

    /** DOCUMENTS_BUCKET이 있으면 S3, 없으면 폴더에 저장한다. */
    @Bean
    AttachmentStore attachmentStore(
            @Value("${DOCUMENTS_BUCKET:}") String bucket,
            @Value("${venfit.files.dir:/tmp/venfit}") Path dir) {
        if (bucket.isBlank()) {
            log.warn("DOCUMENTS_BUCKET이 없어 메일 원문과 첨부를 폴더에 저장합니다. 파드에서는 재시작하면 사라집니다.");
            return new FolderAttachmentStore(dir);
        }
        return new S3AttachmentStore(
                S3Client.builder()
                        .httpClientBuilder(
                                UrlConnectionHttpClient.builder()
                                        .connectionTimeout(Duration.ofSeconds(3))
                                        .socketTimeout(Duration.ofSeconds(10)))
                        .overrideConfiguration(config ->
                                config.apiCallTimeout(Duration.ofSeconds(25))
                                        .apiCallAttemptTimeout(Duration.ofSeconds(10)))
                        .build(),
                S3Presigner.create(),
                bucket);
    }
}
