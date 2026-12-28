package com.venfit.backend.auth;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.apache.catalina.connector.Connector;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 도구 API만 받는 포트(8081). 네트워크 정책이 포트로 나뉘므로 업무 API와 섞이지 않게 한다. */
@Configuration
class ToolSecurity {

    private final Connector connector = new Connector();

    ToolSecurity(@Value("${venfit.tools.port}") int port) {
        connector.setPort(port);
    }

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> toolPort() {
        return factory -> factory.addAdditionalConnectors(connector);
    }

    /** 이 포트로 들어온 요청은 모두 여기서 끝난다. 다른 포트의 도구 주소는 SecurityConfig가 막는다. */
    @Bean
    @Order(1)
    SecurityFilterChain tools(
            HttpSecurity http,
            ToolCaller caller,
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors)
            throws Exception {
        return http.securityMatcher(r -> r.getLocalPort() == connector.getLocalPort())
                .authorizeHttpRequests(a ->
                        a.dispatcherTypeMatchers(DispatcherType.ERROR)
                                .permitAll()
                                .requestMatchers("/tools/**")
                                .authenticated()
                                .anyRequest()
                                .denyAll())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .logout(l -> l.disable())
                .csrf(c -> c.disable()) // 쿠키로 인증하지 않는다
                .addFilterBefore(new CallerFilter(caller, errors), AuthorizationFilter.class)
                .exceptionHandling(e ->
                        e.authenticationEntryPoint((request, response, x) ->
                                        errors.resolveException(
                                                request, response, null, unknownCaller()))
                                .accessDeniedHandler((request, response, x) ->
                                        errors.resolveException(
                                                request,
                                                response,
                                                null,
                                                new ApiException(
                                                        ErrorCode.NOT_FOUND, "대상을 찾을 수 없습니다."))))
                .build();
    }

    @Bean
    WebMvcConfigurer toolRuns(HandlerInterceptor toolGuard) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(toolGuard).addPathPatterns("/tools/**");
            }
        };
    }

    /** AUTH_REQUIRED는 직원의 로그인이 끝났다는 뜻으로만 쓴다. */
    private static ApiException unknownCaller() {
        return new ApiException(ErrorCode.ACTION_NOT_ALLOWED, "에이전트 서비스만 부를 수 있습니다.");
    }

    private static class CallerFilter extends OncePerRequestFilter {

        private static final String BEARER = "Bearer ";

        private final ToolCaller caller;

        private final HandlerExceptionResolver errors;

        CallerFilter(ToolCaller caller, HandlerExceptionResolver errors) {
            this.caller = caller;
            this.errors = errors;
        }

        @Override
        protected void doFilterInternal(
                HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String header = request.getHeader(HttpHeaders.AUTHORIZATION);
            try {
                if (header != null
                        && header.startsWith(BEARER)
                        && !header.substring(BEARER.length()).isBlank()
                        && caller.isAgent(header.substring(BEARER.length()).strip())) {
                    SecurityContextHolder.getContext()
                            .setAuthentication(
                                    UsernamePasswordAuthenticationToken.authenticated(
                                            "venfit-agent", null, List.of()));
                }
            } catch (ApiException e) {
                errors.resolveException(request, response, null, e);
                return;
            }
            chain.doFilter(request, response);
        }
    }
}
