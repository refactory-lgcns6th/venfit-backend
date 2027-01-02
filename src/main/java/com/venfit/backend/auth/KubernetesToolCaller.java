package com.venfit.backend.auth;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.pem.PemSslStoreBundle;
import org.springframework.boot.ssl.pem.PemSslStoreDetails;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** 쿠버네티스 TokenReview로 에이전트 파드의 서비스 계정 토큰인지 확인한다. */
@Component
@Profile("!local")
class KubernetesToolCaller implements ToolCaller {

    private static final Logger log = LoggerFactory.getLogger(KubernetesToolCaller.class);

    private static final String AUDIENCE = "venfit-backend-tools";

    private static final String AGENT = "system:serviceaccount:venfit-agent:agent";

    private final String url;

    /** kubelet이 파드에 넣어 주는 클러스터 인증서(ca.crt)와 이 백엔드의 토큰(token). */
    private final Path account;

    private volatile RestClient client;

    KubernetesToolCaller(
            @Value("${venfit.tools.kubernetes-url}") String url,
            @Value("${venfit.tools.service-account}") Path account) {
        this.url = url;
        this.account = account;
    }

    @Override
    public boolean isAgent(String token) {
        Review review;
        try {
            review = reviewWithRetry(token);
        } catch (RuntimeException e) {
            // 메시지에는 응답 본문이 섞일 수 있어 종류만 남긴다
            log.error("TokenReview 실패 reason={}", e.getClass().getSimpleName());
            throw new ApiException(ErrorCode.POLICY_UNAVAILABLE, "호출자를 확인할 수 없습니다.");
        }
        Status status = review == null ? null : review.status();
        return status != null
                && Boolean.TRUE.equals(status.authenticated())
                && status.audiences() != null
                && status.audiences().contains(AUDIENCE)
                && status.user() != null
                && AGENT.equals(status.user().username());
    }

    /** 잠깐의 장애면 한 번만 더 확인한다. 4xx는 설정 문제라 다시 불러도 같다. */
    private Review reviewWithRetry(String token) {
        try {
            return review(token);
        } catch (HttpClientErrorException e) {
            throw e;
        } catch (RestClientException e) {
            return review(token);
        }
    }

    private Review review(String token) {
        return client().post()
                .uri("/apis/authentication.k8s.io/v1/tokenreviews")
                // 토큰은 kubelet이 바꾸므로 부를 때마다 읽는다
                .headers(h -> h.setBearerAuth(ownToken()))
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                        Map.of(
                                "apiVersion",
                                "authentication.k8s.io/v1",
                                "kind",
                                "TokenReview",
                                "spec",
                                Map.of("token", token, "audiences", List.of(AUDIENCE))))
                .retrieve()
                .body(Review.class);
    }

    private String ownToken() {
        try {
            return Files.readString(account.resolve("token")).strip();
        } catch (IOException e) {
            throw new IllegalStateException("서비스 계정 토큰을 읽을 수 없습니다.");
        }
    }

    private RestClient client() {
        if (client == null) {
            var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2));
            if (url.startsWith("https:")) {
                var trust =
                        PemSslStoreDetails.forCertificate(
                                account.resolve("ca.crt").toUri().toString());
                http.sslContext(
                        SslBundle.of(new PemSslStoreBundle(null, trust)).createSslContext());
            }
            var factory = new JdkClientHttpRequestFactory(http.build());
            factory.setReadTimeout(Duration.ofSeconds(3));
            client = RestClient.builder().baseUrl(url).requestFactory(factory).build();
        }
        return client;
    }

    private record Review(Status status) {}

    /** 쿠버네티스는 authenticated가 거짓이면 필드를 아예 빼고 답한다. */
    private record Status(Boolean authenticated, User user, List<String> audiences) {}

    private record User(String username) {}
}
