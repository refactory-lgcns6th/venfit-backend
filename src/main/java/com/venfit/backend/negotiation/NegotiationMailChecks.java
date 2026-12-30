package com.venfit.backend.negotiation;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.negotiation.NegotiationSupport.Quote;
import com.venfit.backend.rfq.NegotiationMailRules;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 협상 메일의 내용과 발송 조건. 업체에 다른 업체의 이름이나 금액을 알리지 않는다. */
@Component
public class NegotiationMailChecks implements NegotiationMailRules {

    /** 같은 줄의 띄어쓰기. */
    private static final String GAP = "[^\\S\\r\\n]*";

    private static final String RATE =
            "(?:10" + GAP + "%|\\(" + GAP + "10" + GAP + "%" + GAP + "\\))";
    private static final String END = "(?:[\\r\\n.,;:!?)\\]/]|\\z)";

    /** 업체 VAT와 헷갈리는 세금 표현. 글은 {@link #normal}을 거친 것이다. 뒤가 여기 적은 말로 이어질 때만 세금이고 나머지는 업체 이름으로 본다. */
    private static final Pattern TAX =
            Pattern.compile(
                    "부가(?:가치)?세"
                            + GAP
                            + "\\("
                            + GAP
                            + "vat"
                            + GAP
                            + "\\)|(?<![a-z0-9])vat"
                            + GAP
                            + "(?:"
                            + "(?:[은는이가을를]"
                            + GAP
                            + ")?(?:"
                            + RATE
                            + GAP
                            + ")?(?:별도|포함|미포함|불포함|제외)"
                            + "(?="
                            + GAP
                            + "(?:"
                            + END
                            + "|입니다|이며|이고)|[한된]?"
                            + GAP
                            + "(?:금액|가격|단가|견적|총액|합계|기준|조건))"
                            + "|"
                            + RATE
                            + "(?="
                            + GAP
                            + "(?:"
                            + END
                            + "|적용|부과|로"
                            + GAP
                            + "계산)))");

    private final NegotiationSupport support;
    private final JdbcClient jdbc;

    NegotiationMailChecks(NegotiationSupport support, JdbcClient jdbc) {
        this.support = support;
        this.jdbc = jdbc;
    }

    private record Party(String name, boolean mine) {}

    private record Amounts(BigDecimal finalAmount, BigDecimal unitPrice, boolean mine) {}

    @Override
    public boolean check(UUID rfqVendorId, UUID targetVersionId, String subject, String body) {
        String text = normal(subject + "\n" + body);
        BigDecimal target =
                jdbc.sql(
                                "SELECT CAST(content ->> 'targetAmount' AS numeric) FROM venfit.draft_version WHERE draft_version_id = ?")
                        .param(targetVersionId)
                        .query(BigDecimal.class)
                        .single();
        Predicate<String> other = otherNames(rfqVendorId);
        boolean hasOtherName = other.test(text);
        if (!hasOtherName) {
            other = otherAmounts(rfqVendorId, target);
        }
        if (hasOtherName || other.test(text)) {
            List<String> fields = new ArrayList<>();
            if (other.test(normal(subject))) {
                fields.add("subject");
            }
            if (other.test(normal(body))) {
                fields.add("body");
            }
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "다른 업체의 이름이나 금액은 넣을 수 없습니다.", fields);
        }
        // 애매하면 법률 검토를 거치게 한다.
        return support.validQuote(rfqVendorId)
                        .map(Quote::finalAmount)
                        .filter(now -> target.compareTo(now) >= 0)
                        .isEmpty()
                || MailPrices.priceTalk(text, known(rfqVendorId));
    }

    /** 메일에 적혀도 금액이 아닌 이 품목행의 이름·규격·품번·문서번호. */
    private List<String> known(UUID rfqVendorId) {
        return jdbc
                .sql(
                        """
                        SELECT DISTINCT word FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                        JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = r.purchase_request_line_id
                        JOIN venfit.purchase_request p ON p.purchase_request_id = l.purchase_request_id
                        CROSS JOIN LATERAL (VALUES (l.item_name), (l.erp_item_code), (p.erp_pr_no), (v.erp_rfq_no)) AS w (word)
                        WHERE v.rfq_vendor_id = :id AND word IS NOT NULL
                        UNION SELECT s.value #>> '{}' FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                        JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = r.purchase_request_line_id
                        CROSS JOIN LATERAL jsonb_path_query(l.specs, 'strict $.**') AS s (value)
                        WHERE v.rfq_vendor_id = :id AND jsonb_typeof(s.value) IN ('string', 'number')\
                        """)
                .param("id", rfqVendorId)
                .query(String.class)
                .list()
                .stream()
                .map(NegotiationMailChecks::normal)
                .toList();
    }

    private Predicate<String> otherNames(UUID rfqVendorId) {
        var parties =
                jdbc.sql(
                                """
                                SELECT c.vendor_name AS name, v.rfq_vendor_id = me.rfq_vendor_id AS mine
                                FROM venfit.rfq_vendor me JOIN venfit.rfq_vendor v ON v.rfq_id = me.rfq_id JOIN common_mirror.vendor c ON c.vendor_id = v.vendor_id
                                WHERE me.rfq_vendor_id = ?\
                                """)
                        .param(rfqVendorId)
                        .query(Party.class)
                        .list();
        String mine =
                parties.stream()
                        .filter(Party::mine)
                        .map(p -> company(p.name()))
                        .findFirst()
                        .orElse("");
        return text ->
                parties.stream()
                        .filter(p -> !p.mine())
                        .map(p -> company(p.name()))
                        .filter(n -> !n.isEmpty())
                        .anyMatch(n -> {
                            // 이 업체의 이름 안에 다른 업체의 이름이 들어 있을 수 있다. 두 이름이 똑같으면 글만 보고 가릴 수 없어, 받는 업체를
                            // 부른 정상 메일이
                            // 막히지 않게 통과시킨다.
                            String rest =
                                    mine.contains(n)
                                            ? written(mine).matcher(text).replaceAll(" | ")
                                            : text;
                            return written(n).matcher(TAX.matcher(rest).replaceAll(" | ")).find();
                        });
    }

    /**
     * 글자 사이를 띄어 쓴 이름도 찾는다. 영문·숫자로 시작하거나 끝나면 다른 낱말의 일부는 빼되 붙여 쓴 법인 접미사는 넘긴다. 숫자뿐인 이름은 수량·금액과 헷갈려 법인
     * 표기나 회사를 뜻하는 말이 붙을 때만 찾는다.
     */
    private static Pattern written(String name) {
        String letters =
                name.codePoints()
                        .mapToObj(c -> Pattern.quote(Character.toString(c)))
                        .collect(Collectors.joining("\\s*"));
        if (name.matches("\\d+")) {
            return Pattern.compile(
                    "(?<![a-z0-9])(?:(?<=\\(주\\)|주식회사|\\(유\\)|유한회사)"
                            + letters
                            + "(?![,.]?\\d)|"
                            // '사이즈', '사양' 같은 낱말은 회사가 아니다.
                            + letters
                            + GAP
                            + "(?:업체|회사|사(?![이양용항각진람업례전후출은급유])|(?:의"
                            + GAP
                            + ")?견적"
                            + GAP
                            + "보다))");
        }
        return Pattern.compile(
                (name.matches("[a-z0-9].*") ? "(?<![a-z0-9])" : "")
                        + letters
                        + (name.matches(".*[a-z0-9]")
                                ? "(?:co|corp|inc|ltd){0,2}(?![a-z0-9])"
                                : ""));
    }

    private Predicate<String> otherAmounts(UUID rfqVendorId, BigDecimal target) {
        var others = new HashSet<BigDecimal>();
        var allowed = new HashSet<BigDecimal>();
        allowed.add(target.stripTrailingZeros());
        jdbc.sql(
                        """
                        SELECT q.final_amount, q.unit_price, v.rfq_vendor_id = me.rfq_vendor_id AS mine
                        FROM venfit.rfq_vendor me JOIN venfit.rfq_vendor v ON v.rfq_id = me.rfq_id JOIN venfit.quote q ON q.rfq_vendor_id = v.rfq_vendor_id
                        WHERE me.rfq_vendor_id = ?\
                        """)
                .param(rfqVendorId)
                .query(Amounts.class)
                .list()
                .forEach(a -> {
                    for (BigDecimal amount : new BigDecimal[] {a.finalAmount(), a.unitPrice()}) {
                        if (amount != null) {
                            (a.mine() ? allowed : others).add(amount.stripTrailingZeros());
                        }
                    }
                });
        others.removeAll(allowed);
        return text ->
                MailPrices.amounts(text).stream()
                        .map(BigDecimal::stripTrailingZeros)
                        .anyMatch(others::contains);
    }

    /** 전각 숫자와 ㈜ 같은 글자를 풀고 보이지 않는 글자를 지워 같은 글자로 만든다. */
    static String normal(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC)
                .replaceAll("\\p{Cf}", "")
                .toLowerCase(Locale.ROOT);
    }

    /** 띄어쓰기, 대소문자, 전각, 회사 종류 표기를 뺀 업체 이름. */
    public static String company(String name) {
        return normal(name).replaceAll("\\s|\\(주\\)|주식회사|\\(유\\)|유한회사", "");
    }

    private record Mail(
            String vendorStatus,
            boolean targetApproved,
            boolean priceCutRequested,
            boolean reviewed,
            boolean ackRequired,
            boolean acked) {}

    @Override
    public void requireSendable(UUID draftVersionId) {
        Mail mail =
                jdbc.sql(
                                """
                                SELECT v.status AS vendor_status, n.price_cut_requested, n.legal_review IS NOT NULL AS reviewed,
                                       COALESCE(CAST(n.legal_review ->> 'requiresRiskAck' AS boolean), false) AS ack_required, n.legal_ack_at IS NOT NULL AS acked,
                                       EXISTS (SELECT 1 FROM venfit.approval a WHERE a.draft_version_id = d.basis_draft_version_id AND a.decision = 'APPROVED'
                                               AND a.effect_status = 'VALID') AS target_approved
                                FROM venfit.draft_version n JOIN venfit.draft d ON d.draft_id = n.draft_id JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = d.rfq_vendor_id
                                WHERE n.draft_version_id = ?\
                                """)
                        .param(draftVersionId)
                        .query(Mail.class)
                        .single();
        if (!mail.targetApproved() || !"NEGOTIATING".equals(mail.vendorStatus())) {
            throw new ApiException(
                    ErrorCode.TARGET_NOT_APPROVED, "협상 목표가 바뀌었거나 협상이 끝났습니다. 목표를 다시 승인해 주세요.");
        }
        if (mail.priceCutRequested() && !mail.reviewed()) {
            throw new ApiException(
                    ErrorCode.LEGAL_REVIEW_REQUIRED, "단가 인하 요청이 있어 법률 근거 검토가 필요합니다.");
        }
        if (mail.priceCutRequested() && mail.ackRequired() && !mail.acked()) {
            throw new ApiException(ErrorCode.LEGAL_ACK_REQUIRED, "검토 결과의 위험·판단 불가 사유를 먼저 확인해 주세요.");
        }
    }
}
