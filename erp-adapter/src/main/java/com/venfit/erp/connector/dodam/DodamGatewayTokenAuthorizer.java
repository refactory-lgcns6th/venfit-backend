package com.venfit.erp.connector.dodam;

import com.venfit.erp.ApiException;
import com.venfit.erp.port.ContractValues;
import com.venfit.erp.port.MailTokenAuthorizer;
import java.util.Base64;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** 로컬 검증기가 없을 때 도담 gateway에 가벼운 조회를 보내 토큰 유효성을 확인하는 폴백 구현체. */
class DodamGatewayTokenAuthorizer implements MailTokenAuthorizer {

    private final DodamApi dodam;
    private final DodamConfig config;
    private final ObjectMapper json;

    DodamGatewayTokenAuthorizer(DodamApi dodam, DodamConfig config, ObjectMapper json) {
        this.dodam = dodam;
        this.config = config;
        this.json = json;
    }

    @Override
    public void verify(String rawToken, boolean requireWrite) {
        try {
            dodam.listApprovalRequests(
                    config.siteCode(), ContractValues.bearer(rawToken), "venfit-token-check");
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            throw e;
        } catch (RestClientException e) {
            throw new ApiException(503, "MAIL_UNAVAILABLE", "메일 응답을 확인하지 못했습니다.");
        }
        if (requireWrite && !writable(rawToken)) {
            throw new ApiException(403, "ERP_FORBIDDEN", "ERP 권한이 없습니다.");
        }
    }

    /** 서명은 위에서 gateway가 확인했다. 권한을 읽을 수 없는 토큰으로는 보내지 않는다. */
    private boolean writable(String rawToken) {
        String[] parts = rawToken.split("\\.");
        try {
            return parts.length == 3
                    && ContractValues.hasWriteScope(
                            json.readTree(Base64.getUrlDecoder().decode(parts[1])));
        } catch (IllegalArgumentException | JacksonException e) {
            return false;
        }
    }
}
