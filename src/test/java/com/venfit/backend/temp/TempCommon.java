package com.venfit.backend.temp;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.client.RestClient;
import org.springframework.web.servlet.HandlerInterceptor;

/** 시험과 bootTestRun에서 로그인과 토큰 교환을 대신한다. 실제 로그인은 auth의 시험이 본다. */
@TestConfiguration
public class TempCommon {

    /** 시험이 바꾸는 로그인 사용자. null이면 로그인하지 않은 상태다. */
    public static volatile CurrentUser user = new CurrentUser("P20101", Set.of(Role.BUYER));

    /** 로그인이 끝나 ERP용 토큰을 받지 못하게 한다. */
    public static volatile boolean loginEnded;

    /** 로그인 화면 없이 위 사용자로 업무 API를 쓴다. */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    SecurityFilterChain open(HttpSecurity http) throws Exception {
        return http.securityMatcher(request -> true)
                .csrf(c -> c.disable())
                .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .build();
    }

    /** 실행 없이 도구를 부른다. 실제 확인은 auth의 ToolAccessTests가 본다. */
    @Bean
    @Primary
    HandlerInterceptor openTools() {
        return new HandlerInterceptor() {
            @Override
            public boolean preHandle(
                    HttpServletRequest request, HttpServletResponse response, Object handler) {
                if (request.getAttribute(ToolRun.NAME) == null) {
                    request.setAttribute(
                            ToolRun.NAME, new ToolRun(UUID.randomUUID(), "CHAT", "P20101"));
                }
                return true;
            }
        };
    }

    @Bean
    @Primary
    Access access(
            @Value("${venfit.tenant-id}") UUID tenant,
            @Value("${venfit.temp.token-url:}") String tokenUrl,
            @Value("${venfit.temp.reader:VENFIT_COMM}") String reader) {
        return new Access() {
            @Override
            public CurrentUser currentUser() {
                if (user == null) {
                    throw new ApiException(ErrorCode.AUTH_REQUIRED, "로그인이 필요합니다.");
                }
                return user;
            }

            @Override
            public Supplier<CurrentUser> liveUser() {
                return this::currentUser;
            }

            @Override
            public UUID tenantId() {
                return tenant;
            }

            @Override
            public String erpToken(boolean write) {
                if (loginEnded) {
                    throw new ApiException(ErrorCode.AUTH_REQUIRED, "로그인이 끝났습니다. 다시 로그인해 주세요.");
                }
                CurrentUser who = currentUser();
                if (write
                        && !who.roles().contains(Role.BUYER)
                        && !who.roles().contains(Role.REQUESTER)) {
                    throw new ApiException(ErrorCode.ERP_FORBIDDEN, "ERP 쓰기 권한이 없습니다.");
                }
                return token(who.empNo(), write);
            }

            @Override
            public String erpReadToken() {
                return token(reader, false);
            }

            @Override
            public String erpToken(ToolRun run) {
                if (!run.automatic() && loginEnded) {
                    throw new ApiException(ErrorCode.AUTH_REQUIRED, "작업을 시작한 직원의 로그인이 끝났습니다.");
                }
                return run.automatic() ? erpReadToken() : token(run.actor(), false);
            }

            @Override
            public String renewErpToken(String refused) {
                return refused + "-renewed";
            }

            private String token(String emp, boolean write) {
                return tokenUrl.isEmpty()
                        ? "token-" + emp + (write ? "-write" : "")
                        : RestClient.create(tokenUrl)
                                .get()
                                .uri("?emp={e}&write={w}", emp, write ? "1" : "")
                                .retrieve()
                                .body(Map.class)
                                .get("token")
                                .toString();
            }
        };
    }
}
