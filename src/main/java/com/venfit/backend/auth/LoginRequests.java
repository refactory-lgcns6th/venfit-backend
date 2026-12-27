package com.venfit.backend.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** 로그인 화면에 다녀오는 동안의 state, nonce, PKCE 값. 돌아올 때 다른 파드가 받을 수 있어 암호화한 쿠키에 둔다. */
@Component
class LoginRequests implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {

    static final String RETURN_TO = "returnTo";

    private static final Duration LIFE = Duration.ofMinutes(10);

    private static final byte[] CONTEXT = "login-request".getBytes(StandardCharsets.UTF_8);

    private final TokenCipher cipher;

    private final Cookies cookies;

    private final JsonMapper json;

    private final Idp idp;

    LoginRequests(TokenCipher cipher, Cookies cookies, JsonMapper json, Idp idp) {
        this.cipher = cipher;
        this.cookies = cookies;
        this.json = json;
        this.idp = idp;
    }

    @Override
    public void saveAuthorizationRequest(
            OAuth2AuthorizationRequest r,
            HttpServletRequest request,
            HttpServletResponse response) {
        byte[] saved =
                json.writeValueAsBytes(
                        new Saved(r.getState(), r.getAttributes(), Instant.now().plus(LIFE)));
        cookies.write(
                response,
                Cookies.LOGIN,
                Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(cipher.encrypt(saved, CONTEXT)),
                LIFE);
    }

    @Override
    public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request) {
        String value = Cookies.read(request, Cookies.LOGIN);
        if (value == null) {
            return null;
        }
        Saved saved;
        try {
            saved =
                    json.readValue(
                            cipher.decrypt(Base64.getUrlDecoder().decode(value), CONTEXT),
                            Saved.class);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return null;
        }
        if (saved.expiresAt().isBefore(Instant.now())) {
            return null;
        }
        var registration = idp.registration();
        return OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri(registration.getProviderDetails().getAuthorizationUri())
                .clientId(registration.getClientId())
                .redirectUri(registration.getRedirectUri())
                .scopes(registration.getScopes())
                .state(saved.state())
                .attributes(a -> a.putAll(saved.attributes()))
                .build();
    }

    /** 한 번 쓴 값은 지운다. 돌아갈 화면은 로그인이 끝난 뒤 쓰도록 요청에 남긴다. */
    @Override
    public OAuth2AuthorizationRequest removeAuthorizationRequest(
            HttpServletRequest request, HttpServletResponse response) {
        OAuth2AuthorizationRequest saved = loadAuthorizationRequest(request);
        cookies.expire(response, Cookies.LOGIN);
        if (saved != null) {
            request.setAttribute(RETURN_TO, saved.getAttribute(RETURN_TO));
        }
        return saved;
    }

    record Saved(String state, Map<String, Object> attributes, Instant expiresAt) {}
}
