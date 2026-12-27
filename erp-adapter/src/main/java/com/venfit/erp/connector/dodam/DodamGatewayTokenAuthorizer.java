package com.venfit.erp.connector.dodam;

import com.venfit.erp.ApiException;
import com.venfit.erp.port.ContractValues;
import com.venfit.erp.port.MailTokenAuthorizer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;

/** 로컬 검증기가 없을 때 도담 gateway에 가벼운 조회를 보내 토큰 유효성을 확인하는 폴백 구현체. */
class DodamGatewayTokenAuthorizer implements MailTokenAuthorizer {

	private final DodamApi dodam;
	private final DodamConfig config;

	DodamGatewayTokenAuthorizer(DodamApi dodam, DodamConfig config) {
		this.dodam = dodam;
		this.config = config;
	}

	@Override
	public void verify(String rawToken, boolean requireWrite) {
		try {
			dodam.listApprovalRequests(config.siteCode(), ContractValues.bearer(rawToken), "venfit-token-check");
		}
		catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
			throw e;
		}
		catch (RestClientException e) {
			throw new ApiException(503, "MAIL_UNAVAILABLE", "메일 응답을 확인하지 못했습니다.");
		}
	}

}
