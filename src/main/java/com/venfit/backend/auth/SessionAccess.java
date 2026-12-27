package com.venfit.backend.auth;


import java.util.UUID;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

@Component
class SessionAccess implements Access {

	private final UUID tenantId;

	SessionAccess(@Value("${venfit.tenant-id}") UUID tenantId) {
		this.tenantId = tenantId;
	}

	@Override
	public CurrentUser currentUser() {
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		if (authentication != null && authentication.getPrincipal() instanceof Login login) {
			return login.user();
		}
		throw new ApiException(ErrorCode.AUTH_REQUIRED, "로그인이 필요합니다.");
	}

	@Override
	public UUID tenantId() {
		return tenantId;
	}

	@Override
	public String erpToken(boolean write) {
		throw notYet();
	}

	@Override
	public String erpReadToken() {
		throw notYet();
	}

	// shortcut: ERP용 토큰 교환은 이슈 69에서 넣는다. 그 전에는 ERP를 부르지 않고 멈춘다
	private static ApiException notYet() {
		return new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP용 토큰을 아직 받을 수 없습니다.");
	}

}
