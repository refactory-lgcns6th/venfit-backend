package com.venfit.backend.auth;


import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.venfit.backend.auth.LoginSessions.Tokens;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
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
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/** 회사 로그인 서버(시연: Keycloak). 백엔드에서 이곳을 부르는 코드는 여기에만 둔다. */
@Component
class Idp {

	private final ClientRegistration registration;

	@SuppressWarnings("removal")
	private final RestTemplate keys;

	private final RestClient http;

	private final JwtDecoder accessTokens;

	@SuppressWarnings("removal") // NimbusJwtDecoder에 제한 시간을 줄 방법이 RestTemplate뿐이다
	Idp(AuthProperties properties) {
		String endpoint = properties.issuer() + "/protocol/openid-connect";
		// 앱이 뜰 때 로그인 서버를 부르지 않도록 주소를 직접 적는다. 로그인 서버가 꺼져 있어도 앱은 떠야 한다
		this.registration = ClientRegistration.withRegistrationId("idp")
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
		var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
		factory.setReadTimeout(Duration.ofSeconds(5));
		this.keys = new RestTemplate(factory);
		this.http = RestClient.builder()
			.requestFactory(factory)
			.configureMessageConverters(c -> c.registerDefaults().addCustomConverter(new OAuth2AccessTokenResponseHttpMessageConverter()))
			.defaultStatusHandler(new OAuth2ErrorResponseErrorHandler())
			.build();
		// 로그인 토큰에는 aud가 없어, 이 백엔드에 준 토큰인지 azp로 확인한다. 만료 시각은 여유 없이 본다
		this.accessTokens = decoder(List.of(new JwtTimestampValidator(Duration.ZERO), new JwtIssuerValidator(properties.issuer()),
				new JwtClaimValidator<String>("azp", properties.clientId()::equals)));
	}

	ClientRegistration registration() {
		return registration;
	}

	JwtDecoder idTokens() {
		return decoder(List.of(new JwtTimestampValidator(), new OidcIdTokenValidator(registration)));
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
		}
		catch (BadJwtException e) {
			return Optional.empty();
		}
		catch (JwtException e) {
			throw unavailable();
		}
	}

	/** 로그인 서버에서 세션이 끝났으면 AUTH_REQUIRED. 연결하지 못한 것이면 세션을 지우지 않도록 ERP_UNAVAILABLE로 구분한다. */
	Tokens refresh(Tokens tokens) {
		try {
			OAuth2AccessTokenResponse response = post("/token", tokens, Map.of("grant_type", "refresh_token"))
				.body(OAuth2AccessTokenResponse.class);
			return new Tokens(response.getAccessToken().getTokenValue(),
					response.getRefreshToken() == null ? tokens.refresh() : response.getRefreshToken().getTokenValue());
		}
		catch (OAuth2AuthorizationException e) {
			if (ended(e)) {
				throw new ApiException(ErrorCode.AUTH_REQUIRED, "로그인이 끝났습니다. 다시 로그인해 주세요.");
			}
			throw unavailable();
		}
		catch (RestClientException e) {
			throw unavailable();
		}
	}

	void logout(Tokens tokens) {
		try {
			post("/logout", tokens, Map.of()).toBodilessEntity();
		}
		catch (OAuth2AuthorizationException e) {
			if (!ended(e)) {
				throw logoutFailed();
			}
		}
		catch (RestClientException e) {
			throw logoutFailed();
		}
	}

	private RestClient.ResponseSpec post(String path, Tokens tokens, Map<String, String> extra) {
		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.setAll(extra);
		form.add("client_id", registration.getClientId());
		form.add("client_secret", registration.getClientSecret());
		form.add("refresh_token", tokens.refresh());
		return http.post().uri(registration.getProviderDetails().getIssuerUri() + "/protocol/openid-connect" + path)
			.contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form).retrieve();
	}

	private NimbusJwtDecoder decoder(List<OAuth2TokenValidator<Jwt>> validators) {
		var decoder = NimbusJwtDecoder.withJwkSetUri(registration.getProviderDetails().getJwkSetUri()).restOperations(keys).build();
		decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(validators));
		return decoder;
	}

	private static boolean ended(OAuth2AuthorizationException e) {
		return "invalid_grant".equals(e.getError().getErrorCode());
	}

	private static ApiException unavailable() {
		return new ApiException(ErrorCode.ERP_UNAVAILABLE, "회사 로그인 서버에 연결하지 못했습니다. 잠시 뒤 다시 시도해 주세요.");
	}

	private static ApiException logoutFailed() {
		return new ApiException(ErrorCode.ERP_UNAVAILABLE, "벤핏에서는 로그아웃했지만 회사 로그인은 끝내지 못했습니다.");
	}

}
