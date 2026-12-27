package com.venfit.backend.rfq;

import java.util.UUID;

/** 협상 메일을 저장하고 보낼 때 더 확인하는 것. 협상 패키지가 구현한다. */
public interface NegotiationMailRules {

    /** 다른 업체의 이름이나 금액이 있으면 VALIDATION_FAILED. 단가 인하 요청이 있거나 애매하면 true. */
    boolean check(UUID rfqVendorId, UUID targetVersionId, String subject, String body);

    /** 목표 승인이 유효하고 협상 중이며, 단가 인하 요청이면 법률 검토와 필요한 사유 확인을 마쳤는지. */
    void requireSendable(UUID draftVersionId);
}
