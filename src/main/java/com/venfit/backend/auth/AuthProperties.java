package com.venfit.backend.auth;


import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** baseUrl은 브라우저가 보는 벤핏 주소다. ALB가 붙이는 헤더로는 포트를 알 수 없어 설정으로 받는다. sessionKey는 Base64로 적은 32바이트다. */
@ConfigurationProperties("venfit.auth")
record AuthProperties(String issuer, String clientId, String clientSecret, String baseUrl, String sessionKey, List<String> allowedCidrs,
		List<String> trustedProxies) {
}
