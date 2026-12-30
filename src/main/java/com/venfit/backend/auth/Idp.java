package com.venfit.backend.auth;

import com.venfit.backend.auth.LoginSessions.Tokens;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientAuthorizationCodeTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenValidator;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/** 회사 로그인 서버(시연: Keycloak). 백엔드에서 이곳을 부르는 코드는 여기에만 둔다. */
@Component
class Idp {

    private static final Logger log = LoggerFactory.getLogger(Idp.class);

    private static final String ACCESS_TOKEN = "urn:ietf:params:oauth:token-type:access_token";

    private static final String ERP_WRITE = "erp.write";

    private final ClientRegistration registration;

    @SuppressWarnings("removal")
    private final RestTemplate keys;

    private final RestClient http;

    private final JwtDecoder accessTokens;

    private final JwtDecoder erpTokens;

    /** 연동한 ERP의 이름(erp-vdf, erp-dodam). ERP용 토큰의 aud다. */
    private final String audience;

    private final String readSecret;

    @SuppressWarnings("removal") // NimbusJwtDecoder에 제한 시간을 줄 방법이 RestTemplate뿐이다
    Idp(AuthProperties properties) {
        String endpoint = properties.issuer() + "/protocol/openid-connect";
        // 앱이 뜰 때 로그인 서버를 부르지 않도록 주소를 직접 적는다. 로그인 서버가 꺼져 있어도 앱은 떠야 한다
        this.registration =
                ClientRegistration.withRegistrationId("idp")
                        .clientId(properties.clientId())
                        .clientSecret(properties.clientSecret())
                        .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                        .redirectUri(properties.baseUrl() + "/api/v1/auth/callback")
                        .scope("openid")
                        .issuerUri(properties.issuer())
                        .authorizationUri(endpoint + "/auth")
                        .tokenUri(endpoint + "/token")
                        .jwkSetUri(endpoint + "/certs")
                        .userNameAttributeName("sub")
                        .build();
        var factory =
                new JdkClientHttpRequestFactory(
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.keys = new RestTemplate(factory);
        this.http =
                RestClient.builder()
                        .requestFactory(factory)
                        .configureMessageConverters(c ->
                                c.registerDefaults()
                                        .addCustomConverter(
                                                new OAuth2AccessTokenResponseHttpMessageConverter()))
                        .defaultStatusHandler(new ErrorHandler())
                        .build();
        // 로그인 토큰에는 aud가 없어, 이 백엔드에 준 토큰인지 azp로 확인한다. 만료 시각은 여유 없이 본다
        this.accessTokens =
                decoder(
                        List.of(
                                new JwtTimestampValidator(Duration.ZERO),
                                new JwtIssuerValidator(properties.issuer()),
                                new JwtClaimValidator<String>(
                                        "azp", properties.clientId()::equals)));
        this.erpTokens =
                decoder(
                        List.of(
                                new JwtTimestampValidator(),
                                new JwtIssuerValidator(properties.issuer())));
        this.audience = "erp-" + properties.erp();
        this.readSecret = properties.readSecrets().get(properties.erp());
    }

    ClientRegistration registration() {
        return registration;
    }

    JwtDecoder idTokens() {
        return decoder(
                List.of(new JwtTimestampValidator(), new OidcIdTokenValidator(registration)));
    }

    OAuth2AccessTokenResponse exchangeCode(OAuth2AuthorizationCodeGrantRequest request) {
        var client = new RestClientAuthorizationCodeTokenResponseClient();
        client.setRestClient(http);
        return client.getTokenResponse(request);
    }

    /** 만료됐거나 이 백엔드의 토큰이 아니면 비어 있다. */
    Optional<Jwt> verify(String accessToken) {
        try {
            return Optional.of(accessTokens.decode(accessToken));
        } catch (BadJwtException e) {
            return Optional.empty();
        } catch (JwtException e) {
            throw unavailable();
        }
    }

    /** 토큰이 만료되기 전이라도 로그인 서버에서 로그인이 끝났으면 비어 있다. 확인하지 못하면 ERP_UNAVAILABLE. */
    Optional<Jwt> verifyLive(Tokens tokens) {
        Optional<Jwt> token = verify(tokens.access());
        return token.isPresent() && live(tokens) ? token : Optional.empty();
    }

    /** 로그인 토큰에는 aud가 없어 Keycloak이 살아 있어도 비활성으로 답하므로 갱신 토큰으로 묻는다. */
    private boolean live(Tokens tokens) {
        try {
            Introspection answer =
                    read(
                            post(
                                    "/token/introspect",
                                    registration.getClientId(),
                                    registration.getClientSecret(),
                                    Map.of(
                                            "token",
                                            tokens.refresh(),
                                            "token_type_hint",
                                            "refresh_token")),
                            Introspection.class);
            return answer.active();
        } catch (OAuth2AuthorizationException e) {
            log.error("로그인 서버가 로그인 확인을 거절했습니다: {}", e.getError().getErrorCode());
            throw unavailable();
        } catch (HttpClientErrorException e) {
            log.error("로그인 서버가 로그인 확인을 거절했습니다: {}", e.getStatusCode());
            throw unavailable();
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    /** 로그인 서버에서 세션이 끝났으면 AUTH_REQUIRED. 연결하지 못한 것이면 세션을 지우지 않도록 ERP_UNAVAILABLE로 구분한다. */
    Tokens refresh(Tokens tokens) {
        try {
            OAuth2AccessTokenResponse response =
                    read(
                            post("/token", tokens, Map.of("grant_type", "refresh_token")),
                            OAuth2AccessTokenResponse.class);
            return new Tokens(
                    response.getAccessToken().getTokenValue(),
                    response.getRefreshToken() == null
                            ? tokens.refresh()
                            : response.getRefreshToken().getTokenValue());
        } catch (OAuth2AuthorizationException e) {
            if (ended(e)) {
                throw new ApiException(ErrorCode.AUTH_REQUIRED, "로그인이 끝났습니다. 다시 로그인해 주세요.");
            }
            throw unavailable();
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    /** 직원의 로그인 토큰을 연동한 ERP 하나만 받는 토큰으로 바꾼다. */
    String erpToken(String loginToken, boolean write) {
        OAuth2AccessTokenResponse response;
        try {
            response =
                    erpToken(
                            registration.getClientId(),
                            registration.getClientSecret(),
                            Map.of(
                                    "grant_type",
                                    AuthorizationGrantType.TOKEN_EXCHANGE.getValue(),
                                    "subject_token",
                                    loginToken,
                                    "subject_token_type",
                                    ACCESS_TOKEN,
                                    "requested_token_type",
                                    ACCESS_TOKEN,
                                    "scope",
                                    audience + "-aud" + (write ? " " + ERP_WRITE : "")));
        } catch (OAuth2AuthorizationException e) {
            // 토큰은 아직 살아 있어도 로그인 서버에서 로그인이 끝났으면 Keycloak은 invalid_request와 이 설명으로 거절한다.
            // 교환 기능이 꺼져 있을 때도 같은 코드라, 다시 로그인해도 풀리지 않는 설정 문제와 설명으로 나눈다
            if (ended(e) || "Invalid token".equals(e.getError().getDescription())) {
                throw new ApiException(ErrorCode.AUTH_REQUIRED, "로그인이 끝났습니다. 다시 로그인해 주세요.");
            }
            log.error("로그인 서버가 ERP용 토큰 교환을 거절했습니다: {}", e.getError().getErrorCode());
            throw unavailable();
        }
        // 권한이 없는 직원이면 로그인 서버가 오류를 내지 않고 erp.write만 빼고 준다
        if (write && !response.getAccessToken().getScopes().contains(ERP_WRITE)) {
            throw new ApiException(ErrorCode.ERP_FORBIDDEN, "ERP 쓰기 권한이 없습니다.");
        }
        return response.getAccessToken().getTokenValue();
    }

    /** 조회 전용 계정의 토큰. */
    String erpReadToken() {
        try {
            return erpToken(
                            "svc-" + audience + "-read",
                            readSecret,
                            Map.of(
                                    "grant_type",
                                    AuthorizationGrantType.CLIENT_CREDENTIALS.getValue()))
                    .getAccessToken()
                    .getTokenValue();
        } catch (OAuth2AuthorizationException e) {
            log.error("로그인 서버가 ERP 조회 계정의 토큰을 거절했습니다: {}", e.getError().getErrorCode());
            throw unavailable();
        }
    }

    static boolean canWrite(String scope) {
        return scope != null && List.of(scope.split(" ")).contains(ERP_WRITE);
    }

    private OAuth2AccessTokenResponse erpToken(
            String clientId, String secret, Map<String, String> form) {
        try {
            OAuth2AccessTokenResponse response =
                    read(post("/token", clientId, secret, form), OAuth2AccessTokenResponse.class);
            if (!List.of(audience)
                    .equals(
                            erpTokens
                                    .decode(response.getAccessToken().getTokenValue())
                                    .getAudience())) {
                log.error("로그인 서버가 준 ERP용 토큰의 대상이 {} 하나가 아닙니다. realm 설정을 확인하세요.", audience);
                throw unavailable();
            }
            return response;
        } catch (JwtException | RestClientException e) {
            throw unavailable();
        }
    }

    void logout(Tokens tokens) {
        try {
            post("/logout", tokens, Map.of()).toBodilessEntity();
        } catch (OAuth2AuthorizationException e) {
            if (!ended(e)) {
                throw logoutFailed();
            }
        } catch (RestClientException e) {
            throw logoutFailed();
        }
    }

    private RestClient.ResponseSpec post(String path, Tokens tokens, Map<String, String> extra) {
        var form = new HashMap<>(extra);
        form.put("refresh_token", tokens.refresh());
        return post(path, registration.getClientId(), registration.getClientSecret(), form);
    }

    private RestClient.ResponseSpec post(
            String path, String clientId, String secret, Map<String, String> extra) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.setAll(extra);
        form.add("client_id", clientId);
        form.add("client_secret", secret);
        return http.post()
                .uri(
                        registration.getProviderDetails().getIssuerUri()
                                + "/protocol/openid-connect"
                                + path)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve();
    }

    private static <T> T read(RestClient.ResponseSpec response, Class<T> type) {
        T body = response.body(type);
        if (body == null) {
            throw new RestClientException("로그인 서버의 답이 비어 있습니다.");
        }
        return body;
    }

    private NimbusJwtDecoder decoder(List<OAuth2TokenValidator<Jwt>> validators) {
        var decoder =
                NimbusJwtDecoder.withJwkSetUri(registration.getProviderDetails().getJwkSetUri())
                        .restOperations(keys)
                        .build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(validators));
        return decoder;
    }

    private record Introspection(boolean active) {}

    /** 앞단이 JSON이 아닌 400을 주면 읽기 오류가 그대로 나가 422나 500이 되므로 연결 실패와 같게 다룬다. */
    private static class ErrorHandler extends OAuth2ErrorResponseErrorHandler {
        @Override
        public void handleError(URI url, HttpMethod method, ClientHttpResponse response)
                throws IOException {
            try {
                super.handleError(url, method, response);
            } catch (HttpMessageNotReadableException e) {
                throw new RestClientException("로그인 서버의 오류 응답을 읽지 못했습니다.");
            }
        }
    }

    private static boolean ended(OAuth2AuthorizationException e) {
        return "invalid_grant".equals(e.getError().getErrorCode());
    }

    private static ApiException unavailable() {
        return new ApiException(
                ErrorCode.ERP_UNAVAILABLE, "회사 로그인 서버에 연결하지 못했습니다. 잠시 뒤 다시 시도해 주세요.");
    }

    private static ApiException logoutFailed() {
        return new ApiException(ErrorCode.ERP_UNAVAILABLE, "벤핏에서는 로그아웃했지만 회사 로그인은 끝내지 못했습니다.");
    }
}
