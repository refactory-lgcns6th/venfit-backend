package com.venfit.backend.negotiation;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/**
 * 협상 메일 글에서 금액을 읽는다. 글은 전각을 풀고 소문자로 바꾼 것이다.
 *
 * <p>단가 인하 요청을 놓치면 법률 검토 없이 나가므로, 품번·날짜·수량으로 설명되지 않는 큰 수는 모두 금액으로 본다.
 */
final class MailPrices {

    private static final String HANGUL_DIGIT = "일이삼사오육칠팔구";
    private static final String WON =
            "원(?![가-힣]|\\s*[a-z])|원(?=에|으로|을|은|이|도|정|만|대|까|부|씩|선|짜|쯤|가량|보다|입|의)";

    /** 금액이나 할인을 말하는 글자. '지원가능'의 '원가', '역할인지'의 '할인', '확인하여'의 '인하'처럼 다른 낱말에 든 것은 뺀다. */
    private static final Pattern WORDS =
            Pattern.compile(
                    "(?<!첨)단가|금액|가격|공급가(?!능)|총액|가액|판매가(?!능)|납품가(?!능)|견적가(?!능)|(?<!지)원가(?!능)|(?:최종|시장|정상|희망|제시|입찰|예정)가(?!능|공)|(?<![준장설])비용|대금|예산|운임|(?:운송|배송|가공|재료|인건)비|양보"
                            + "|(?<!역)할인|네고|깎|감액|에누리|디스카운트|디씨|(?<![가-힣])디시|discount|nego(?!t)|price|\\bcost|krw|₩|\\bwon\\b"
                            + "|(?<![가-힣])값|(?:제품|물건|품목)값|(?<![가-힣])인하|(?:추가|재|더)인하|낮[추춰출은게]|저렴|절감|(?<![비감러휩워])(?:싸(?!이)|싼)"
                            + "|견적(?:서|가|금액)?(?:을|를|이|은)?\\s*(?:(?:조금|좀|더|다시|한번|너무|다소|많이)\\s*)*(?:내려(?!받)|내리|내릴|조정|조율|낮|줄|빼|비싸|비쌉|높)"
                            // 무엇을 줄일지 적지 않은 부탁. 납기나 일정을 줄여 달라는 것은 뺀다.
                            + "|(?<!(?:납기|납품일|기간|일정|기일|일수|시간|리드타임)[을를도]?\\s{0,2})(?<!(?:조금|좀|더|많이)\\s{0,2})(?:(?:조금|좀|더|많이)만?\\s*)+(?:내려(?!받)|내리|내릴|빼|줄여\\s*주)"
                            + "|(?<![a-z0-9/])d[./ ]?c\\.?\\s*(?:부탁|해|요청|가능|적용|문의|\\d+\\s*(?:%|프로|만))"
                            + "|\\d\\s*(?:%|퍼센트|프로(?!젝|그|토|세|파))|\\d\\s*할(?!당)|[일이삼사오]\\s*할\\s*(?:만|정도|인하|빼)"
                            + "|\\d\\s*[십백천만억]*\\s*(?:"
                            + WON
                            + ")"
                            + "|(?<![가-힣])(?=["
                            + HANGUL_DIGIT
                            + "\\s]*[십백천만])["
                            + HANGUL_DIGIT
                            + "십백천만억]{1,9}\\s*["
                            + HANGUL_DIGIT
                            + "십백천]{0,7}\\s*(?:"
                            + WON
                            + ")"
                            + "|(?<![가-힣])["
                            + HANGUL_DIGIT
                            + "]?[십백천]["
                            + HANGUL_DIGIT
                            + "십백천]*\\s*만\\s*(?:에|으로|까지|정도|대|선)");

    /** '단 가 인 하'처럼 한 글자씩 띄어 쓴 낱말. */
    private static final Pattern SPACED =
            Pattern.compile(
                    "(?<![가-힣])(?:(?:[가-힣]\\s){2,}[가-힣](?![가-힣])|(?:단\\s가|금\\s액|가\\s격|할\\s인|인\\s하)(?![가-힣]{2}))");

    /** 할인율이 아닌 비율. '순도 99.5%', '100% 동일'. */
    private static final Pattern RATIO =
            Pattern.compile(
                    "(?:순도|농도|습도|함량|오차|정밀도|수율|불량률)[가-힣]?\\s*[±~약]*\\s*\\d+(?:\\.\\d+)?\\s*(?:%|퍼센트|프로)"
                            + "|(?<![\\d.])(?:9\\d(?:\\.\\d+)?|100)\\s*%(?!\\s*(?:로|수준|에|선|만))");

    /** 금액이 아닌 까닭이 있는 수. 지우고 남은 큰 수를 금액으로 본다. */
    private static final List<Pattern> EXPLAINED =
            List.of(
                    // 날짜와 연도
                    Pattern.compile(
                            "(?<![\\d,.])20\\d\\d\\s*[./-]\\s*\\d{1,2}(?:\\s*[./-]\\s*\\d{1,2})?(?![\\d,])"),
                    Pattern.compile(
                            "(?<![\\d,.])(?:20)?[2-3]\\d(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])(?![\\d,]|\\s*(?:원|krw))"),
                    Pattern.compile("(?<![\\d,.])20[2-3]\\d(?![\\d,]|\\.\\d|\\s*[원만천k])"),
                    Pattern.compile("https?://\\S+|\\S+@\\S+"),
                    // 전화번호, 문서번호, 우편번호, 규격 번호, 품번
                    Pattern.compile(
                            "내선\\s*(?:번호)?\\s*:?\\s*\\d+|\\+\\d{2}[\\d .-]{8,}|(?<![\\d,.])0\\d{1,2}[-. )]+\\d{3,4}[-. ]\\d{4}(?!\\d)|(?<![\\d,.])\\d{1,4}(?:-\\d{1,8})+(?![\\d,]|\\s*(?:원|krw))"),
                    Pattern.compile(
                            "(?:번호|요청|주문|문서|\\b(?:pr|po|rfq|no)\\b\\.?|#)\\s*[:]?\\s*\\d{7,}(?<!00)(?![\\d,]|\\s*(?:원|krw))"),
                    Pattern.compile(
                            "(?<![\\d,.'’])(?<!\\d )0\\d+(?![\\d,])|\\(\\d{5}\\)(?<!00\\))|우편번호\\s*:?\\s*\\d{5}"),
                    Pattern.compile(
                            "\\b(?:iso|ks|jis|astm|din|sus|sts|iec|en)\\s?(?:[a-z]\\s?)?\\d+(?:[-:]\\d+)*"),
                    Pattern.compile("(?<![a-z0-9])[a-z][a-z0-9_./-]*\\d[a-z0-9_-]*"),
                    // 수량과 치수
                    Pattern.compile("\\d[\\d,.]*(?:\\s?[x×*]\\s?\\d[\\d,.]*)+\\s?(?:mm|cm|m)\\b"),
                    Pattern.compile(
                            "\\d[\\d,]*(?:\\.\\d+)?\\s?(?:[십백]?[천만]\\s?)?(?:개(?!당|선|별|월)|년|호(?!환)|번|건|장(?!비|치|기)|매(?!우|입)|부(?!탁|터|담)|대(?![로에까초중신비])|세트|박스|롤|시간|톤|도씨|°c"
                                    + "|(?:ea|pcs|set|box|roll|kg|g|mg|mm|cm|m|km|um|v|kw|hz|khz|rpm|l|ml|pa|bar|psi)(?![a-z]))"));

    /** 까닭을 찾지 못한 큰 수. 1,000 이상이거나 만·천·k가 붙은 것. */
    private static final Pattern UNEXPLAINED =
            Pattern.compile(
                    "(?<![\\d.])[1-9]\\d{3,}|(?<![\\d.])[1-9]\\d{0,2}(?:[,.'’ ]{1,2}\\d{3})+(?!\\d)"
                            + "|\\d\\s?(?:[십백]?[만억](?![나남들약족큼일])|천(?!안)|백(?!업)|k(?![a-z]))");

    /** 세 자리씩 끊어 적은 금액. 앞의 다른 숫자까지 이어질 수 있어 뒤에서부터의 묶음도 본다. */
    private static final Pattern GROUPED =
            Pattern.compile("(?<!\\d)\\d{1,3}(?:[,.'’ ]{1,2}\\d{3})+(?!\\d)");

    private static final Pattern NUMBER = Pattern.compile("\\d[\\d,]*(?:\\.\\d+)?");
    private static final Pattern TOKEN =
            Pattern.compile(NUMBER.pattern() + "|[" + HANGUL_DIGIT + "십백천만억]|k(?![a-z])");
    private static final Pattern JOINED = Pattern.compile("\\s?(?:원\\s?)?");

    /** 이 앞의 수는 금액의 끝자리다. '20만 8천 2개'의 2는 아니다. */
    private static final Pattern AMOUNT_END =
            Pattern.compile("\\s*(?:원|krw|에|으로|수준|까지|정도|[^가-힣a-z0-9\\s]|$).*", Pattern.DOTALL);

    private MailPrices() {}

    /**
     * @param known 이 구매요청의 품목명·규격·품번·문서번호. 여기 적힌 수는 금액이 아니다.
     */
    static boolean priceTalk(String text, Collection<String> known) {
        String rest = SPACED.matcher(text).replaceAll(m -> m.group().replaceAll("\\s", ""));
        for (String word : known) {
            if (word.length() > 2) {
                rest =
                        rest.replaceAll(
                                "(?<![\\d.,])"
                                        + Pattern.quote(word)
                                        + "(?![\\d,]|\\.\\d|\\s*(?:[십백천만억원]|krw))",
                                " | ");
            }
        }
        rest = RATIO.matcher(rest).replaceAll(" | ");
        if (WORDS.matcher(rest).find()) {
            return true;
        }
        for (Pattern explained : EXPLAINED) {
            rest = explained.matcher(rest).replaceAll(" | ");
        }
        return UNEXPLAINED.matcher(rest).find();
    }

    /** 글에 적힌 금액일 수 있는 모든 수. 여러 뜻으로 읽히면 모두 넣는다. */
    static Set<BigDecimal> amounts(String text) {
        var amounts = new HashSet<BigDecimal>();
        NUMBER.matcher(text).results().forEach(m -> amounts.add(number(m.group())));
        GROUPED.matcher(text)
                .results()
                .forEach(m -> {
                    String[] groups = m.group().split("[,.'’ ]+");
                    for (int i = 0; i < groups.length - 1; i++) {
                        amounts.add(
                                new BigDecimal(
                                        String.join(
                                                "", Arrays.copyOfRange(groups, i, groups.length))));
                    }
                });
        var reader = new Reader(amounts);
        int end = 0;
        for (MatchResult m : TOKEN.matcher(text).results().toList()) {
            if (!JOINED.matcher(text.substring(end, m.start())).matches()) {
                reader.finish(text.substring(end));
            }
            reader.read(m.group());
            end = m.end();
        }
        reader.finish(text.substring(end));
        return amounts;
    }

    private static BigDecimal number(String digits) {
        return new BigDecimal(digits.replace(",", ""));
    }

    /** '20만 8천', '208천', '이십만 팔천', '0.208백만'을 한 수로 읽는다. 단위가 다시 커지면 다른 금액이다. */
    private static final class Reader {

        private final Set<BigDecimal> amounts;

        /** 만·억까지 끝난 부분, 그 아래 천·백·십의 합, 아직 단위가 붙지 않은 수. */
        private BigDecimal done = BigDecimal.ZERO;

        private BigDecimal section = BigDecimal.ZERO;
        private BigDecimal number;
        private BigDecimal lastBig;
        private BigDecimal lastSmall;

        Reader(Set<BigDecimal> amounts) {
            this.amounts = amounts;
        }

        void read(String token) {
            switch (token) {
                case "십" -> small(BigDecimal.TEN);
                case "백" -> small(BigDecimal.valueOf(100));
                case "천", "k" -> small(BigDecimal.valueOf(1000));
                case "만" -> big(BigDecimal.valueOf(10_000));
                case "억" -> big(BigDecimal.valueOf(100_000_000));
                default -> {
                    BigDecimal value =
                            HANGUL_DIGIT.contains(token)
                                    ? BigDecimal.valueOf(HANGUL_DIGIT.indexOf(token) + 1)
                                    : number(token);
                    BigDecimal last = lastSmall != null ? lastSmall : lastBig;
                    if (number != null || last != null && value.compareTo(last) >= 0) {
                        finish("");
                    }
                    number = value;
                }
            }
        }

        private void small(BigDecimal unit) {
            BigDecimal value = (number == null ? BigDecimal.ONE : number).multiply(unit);
            number = null;
            if (lastSmall != null && unit.compareTo(lastSmall) >= 0
                    || lastBig != null && section.add(value).compareTo(lastBig) >= 0) {
                finish("");
            }
            section = section.add(value);
            lastSmall = unit;
        }

        private void big(BigDecimal unit) {
            BigDecimal value = number == null ? section : section.add(number);
            if (lastBig != null && unit.compareTo(lastBig) >= 0) {
                // '20만 8천만 맞춰'의 끝 '만'은 단위가 아니다.
                amounts.add(done.add(value));
                amounts.add(done);
                done = BigDecimal.ZERO;
            }
            done = done.add((value.signum() == 0 ? BigDecimal.ONE : value).multiply(unit));
            section = BigDecimal.ZERO;
            number = null;
            lastBig = unit;
            lastSmall = null;
        }

        void finish(String next) {
            BigDecimal sum = done.add(section);
            if (number != null) {
                amounts.add(sum.add(number));
            }
            if (number == null
                    || number.compareTo(BigDecimal.valueOf(100)) < 0
                    || !AMOUNT_END.matcher(next).matches()) {
                amounts.add(sum);
            }
            done = BigDecimal.ZERO;
            section = BigDecimal.ZERO;
            number = null;
            lastBig = null;
            lastSmall = null;
        }
    }
}
