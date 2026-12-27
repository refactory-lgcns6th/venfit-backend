package com.venfit.backend.auth;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * baseUrl은 브라우저가 보는 벤핏 주소다. ALB가 붙이는 헤더로는 포트를 알 수 없어 설정으로 받는다. sessionKey는 Base64로 적은 32바이트다. erp는
 * 연동한 ERP(vdf, dodam), readSecrets는 ERP별 조회 전용 계정의 비밀 값이다.
 */
@ConfigurationProperties("venfit.auth")
record AuthProperties(
        String issuer,
        String clientId,
        String clientSecret,
        String baseUrl,
        String sessionKey,
        List<String> allowedCidrs,
        List<String> trustedProxies,
        String erp,
        Map<String, String> readSecrets) {

    AuthProperties {
        erp = erp.toLowerCase(Locale.ROOT);
        if (!Set.of("vdf", "dodam").contains(erp) || readSecrets.getOrDefault(erp, "").isBlank()) {
            throw new IllegalArgumentException(
                    "ERP_TYPE(VDF, DODAM)과 그 ERP의 SVC_ERP_..._READ_CLIENT_SECRET이 필요합니다.");
        }
    }
}
