package com.venfit.backend.negotiation;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MailPricesTests {

    private static final List<String> KNOWN =
            List.of("글라스 리프트 핀 알루미나 1250", "mat-100110", "10001046", "24000");

    @ParameterizedTest
    @ValueSource(
            strings = {
                "18만에 맞춰 주세요.",
                "180000KRW에 가능할까요?",
                "값을 조금 내려 주세요.",
                "디씨 부탁드립니다.",
                "180천에 부탁드립니다.",
                "180K에 가능할까요?",
                "180 000에 부탁드립니다.",
                "개당 9500에 맞춰 주세요.",
                "공급가를 내려 주세요.",
                "총액을 줄여 주세요.",
                "견적을 조금 내려 주세요.",
                "견적을 조정해 주세요.",
                "D.C. 부탁드립니다.",
                "DC 2만 해 주세요.",
                "단 가 인 하 를 부탁드립니다.",
                "단 가를 다시 봐 주세요.",
                "1할만 빼 주세요.",
                "십팔만 원에 부탁드립니다.",
                "이십만에 맞춰 주세요.",
                "만 원만 빼 주세요.",
                "5% 빼 주세요.",
                "5프로만 부탁드립니다.",
                "기존의 95%로 맞춰 주세요.",
                "180,000",
                "180'000에 부탁드립니다.",
                "18.5만에 부탁드립니다.",
                "180000부터 가능할까요?",
                "180000대로 맞춰 주세요.",
                "180000 부탁드립니다.",
                "1.8억에 맞춰 주세요.",
                "추가인하 가능할까요?",
                "견적이 너무 비쌉니다.",
                "조금 더 싸게 부탁드립니다.",
                "수량 1,000개에 180000으로 부탁드립니다.",
                "2027년에는 180000으로 부탁드립니다.",
                "24000원에 부탁드립니다.",
                "최종가를 한 번 더 검토해 주실 수 있을까요?",
                "마지막으로 조금 더 양보해 주실 수 있을까요?",
                "운임을 빼고 다시 견적 주실 수 있을까요?",
                "조금 더 줄여 주실 수 있을까요?",
                "조금만 더 빼 주실 수 있을까요?",
                "18만 언더로 가능하실까요?",
                "19만 5천에 해 주시면 확정하겠습니다.",
                "단\u200b가를 봐 주세요."
            })
    void findsPriceTalk(String text) {
        assertThat(MailPrices.priceTalk(NegotiationMailChecks.normal(text), KNOWN)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "수량 1,000개의 납기를 7일로 맞춰 주세요.",
                "수량 10000개의 납기를 당겨 주세요.",
                "1만 개를 나누어 보내 주세요.",
                "납품일을 20261231로 바꿔 주세요.",
                "납품일을 2026-12-31로 바꿔 주세요.",
                "2026. 12. 31.까지 부탁드립니다.",
                "입고지는 경기도 화성시 삼성로 1 (10881)입니다.",
                "구매요청 10001046 건의 납기입니다.",
                "구매요청 10001099 건의 납기입니다.",
                "순도 99.5% 알루미나로 7일 안에 부탁드립니다.",
                "99.5% 알루미나의 납기입니다.",
                "DC 전원 모듈의 납기입니다.",
                "AC/DC 컨버터 납기 단축을 부탁드립니다.",
                "DC 24V 제품입니다.",
                "파이 10 원형 플레이트의 납기입니다.",
                "날인하여 보내 주세요.",
                "지연에 기인하는 문제입니다.",
                "확인하여 승인하겠습니다.",
                "2027 프로젝트 일정에 맞춰 주세요.",
                "납기를 둘러싼 일정입니다.",
                "설비가 비싸서 멈출 수 없습니다.",
                "7일 안에 지원가능할까요?",
                "견적가능 여부와 납품가능 일정을 알려 주세요.",
                "준비용 자재입니다.",
                "역할인지 확인해 주세요.",
                "담당자 010-1234-5678, 02 123 4567로 연락 주세요.",
                "ISO 9001 인증품입니다.",
                "글라스 리프트 핀 알루미나 1250 MAT-100110",
                "길이 24000 규격의 납기입니다.",
                "1200 x 800 mm 규격입니다.",
                "사원이 확인합니다.",
                "납기를 7일에서 5일로 줄여 주세요.",
                "보내 주신 견적의 납기를 조금 더 줄여 주실 수 있을까요?",
                "제작 일정을 좀 줄여 주세요.",
                "문의는 구매팀 02-1234-5678 내선 1234로 연락 부탁드립니다.",
                "최종가능 일정을 알려 주세요.",
                "발주번호 4500012345 건 납기입니다.",
                "https://example.com/180000 을 참고해 주세요."
            })
    void leavesDeliveryTalkAlone(String text) {
        assertThat(MailPrices.priceTalk(NegotiationMailChecks.normal(text), KNOWN)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "208,000원",
                "20만 8000에 가능",
                "20만8000 수준",
                "208K",
                "208, 000원",
                "208'000원",
                "20만 팔천 원",
                "이십만 8천 원",
                "이십만팔천원",
                "20만원 8천원",
                "수량 1만 208천원",
                "20만 8천 원",
                "20만8천원",
                "208천원",
                "20.8만원",
                "208 000원",
                "208.000원",
                "2십만 8천원",
                "0.208백만원",
                "208000KRW",
                "20만 8천만 맞춰",
                "20만 8천원만 가능",
                "20만 8천 2개",
                "2개만 20만 8천",
                "수량 2 20만 8천원",
                "3천 208000원"
            })
    void readsTheAmountHoweverItIsWritten(String text) {
        assertThat(MailPrices.amounts(NegotiationMailChecks.normal(text)))
                .anyMatch(a -> a.compareTo(BigDecimal.valueOf(208000)) == 0);
    }

    /** 자기 금액의 앞부분이 다른 업체의 금액과 같아도 막지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"20만 8천 원", "20만 8000원", "이십만 팔천 원", "208천원"})
    void doesNotReadAPartAsAnAmount(String text) {
        assertThat(MailPrices.amounts(NegotiationMailChecks.normal(text)))
                .noneMatch(a -> a.compareTo(BigDecimal.valueOf(200000)) == 0);
    }
}
