package com.venfit.backend.auth;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import org.springframework.security.web.util.matcher.IpAddressMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/** 업무 API를 사내망에서만 받는다. 도구 API와 상태 확인은 클러스터 안에서 부르므로 보지 않는다. */
class NetworkFilter extends OncePerRequestFilter {

    private final List<IpAddressMatcher> allowed;

    private final List<IpAddressMatcher> proxies;

    private final HandlerExceptionResolver errors;

    NetworkFilter(AuthProperties properties, HandlerExceptionResolver errors) {
        this.allowed = properties.allowedCidrs().stream().map(IpAddressMatcher::new).toList();
        this.proxies = properties.trustedProxies().stream().map(IpAddressMatcher::new).toList();
        this.errors = errors;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !SecurityConfig.API.matches(request);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (matches(allowed, client(request))) {
            chain.doFilter(request, response);
            return;
        }
        errors.resolveException(
                request,
                response,
                null,
                new ApiException(ErrorCode.NETWORK_NOT_ALLOWED, "사내망이나 VPN으로 접속해 주세요."));
    }

    /** ALB는 자신이 받은 상대 주소를 맨 뒤에 붙인다. 앞쪽 값은 사용자가 지어낼 수 있어 쓰지 않는다. */
    private String client(HttpServletRequest request) {
        var forwarded = Collections.list(request.getHeaders("X-Forwarded-For"));
        if (forwarded.isEmpty() || !matches(proxies, request.getRemoteAddr())) {
            return request.getRemoteAddr();
        }
        String last = forwarded.getLast();
        return last.substring(last.lastIndexOf(',') + 1).trim();
    }

    private static boolean matches(List<IpAddressMatcher> ranges, String address) {
        try {
            return ranges.stream().anyMatch(r -> r.matches(address));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
