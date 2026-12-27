package com.venfit.sync;

import java.net.URI;
import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("venfit.sync")
public record SyncProperties(
        URI apiUrl,
        String customerId,
        String customerKey,
        String manifestAlg,
        String manifestKeyId,
        Path publicKeyFile,
        int maxDeletePercent,
        String jobName,
        boolean pendingOnly) {

    public SyncProperties {
        if (!"https".equals(apiUrl.getScheme()) && !"127.0.0.1".equals(apiUrl.getHost())) {
            throw new IllegalArgumentException("api_url은 https여야 한다"); // 고객사 키가 평문으로 나가지 않게
        }
        if (maxDeletePercent < 0 || maxDeletePercent > 100) {
            throw new IllegalArgumentException("MIRROR_MAX_DELETE_PERCENT는 0~100이어야 한다");
        }
    }
}
