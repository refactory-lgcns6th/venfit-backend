package com.venfit.backend.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.temp.TempCommon;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

/** T-03의 저장 규칙. 실행과 소유 확인은 auth의 ToolAccessTests가 본다. */
@IntegrationTest
class PrDraftsTests {

    static final String SEED_LINE = "10000000-0000-4000-8000-000000000011";

    static final String BOLT =
            """
            {"lineNo":1,"rawText":"비밀 볼트 200개","itemName":"볼트","specs":{"category":["체결"],"specList":[{"specName":"호칭","unit":"mm","value":8},{"specName":"재질","categorical":"SUS304"}]},
             "requestedQty":"200.000","requestedUom":"EA","requestedDeliveryDate":"2027-01-20","missingFields":[]}\
            """;

    static final String VALVE =
            """
            {"lineNo":2,"rawText":"밸브도요","itemName":"밸브","specs":null,"requestedQty":null,"requestedUom":null,"requestedDeliveryDate":null,"missingFields":["specs","requestedQty","requestedUom","requestedDeliveryDate"]}\
            """;

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JsonMapper json;

    UUID draft;
    UUID run;

    @BeforeEach
    void issued() {
        draft =
                jdbc.sql(
                                """
                                INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, status)
                                SELECT tenant_id, conversation_id, requester_emp_no, 'DRAFTING' FROM venfit.purchase_request RETURNING purchase_request_id\
                                """)
                        .query(UUID.class)
                        .single();
        run =
                jdbc.sql(
                                """
                                INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, actor, purchase_request_id)
                                SELECT tenant_id, 'CHAT_TURN', 'draft-test', 'CHAT', 'RUNNING', 'M20101', purchase_request_id
                                FROM venfit.purchase_request WHERE purchase_request_id = ? RETURNING task_run_id\
                                """)
                        .param(draft)
                        .query(UUID.class)
                        .single();
    }

    @Test
    void firstSaveKeepsWhatWasSaidAndMarksWhatIsMissing() {
        assertThat(save(1, BOLT, VALVE)).isEqualTo("200 2");
        assertThat(request()).isEqualTo("ANSWER_WAIT 2");
        assertThat(line(1))
                .isEqualTo(
                        "비밀 볼트 200개|볼트|200.000|EA|2027-01-20|{erpItemCode}|ITEM_LOOKUP_WAIT|-|-");
        assertThat(line(2))
                .isEqualTo(
                        "밸브도요|밸브|-|-|-|{specs,requestedQty,requestedUom,requestedDeliveryDate,erpItemCode}|NEEDS_ANSWER|-|-");
        assertThat(count("term_id IS NOT NULL")).isZero();
        assertThat(
                        jdbc.sql(
                                        "SELECT (SELECT count(*) FROM venfit.execution) + (SELECT count(*) FROM venfit.draft)")
                                .query(Integer.class)
                                .single())
                .isZero();
    }

    /** 모자란 항목을 어느 행의 것인지와 함께 알린다. 품목코드가 없는 행에 이미 답한 수량은 넣지 않는다. */
    @Test
    void refusedSubmissionListsEveryMissingFieldOfEachLine() throws Exception {
        save(1, BOLT, VALVE);
        var refused = json.readTree(submitted(2).getContentAsString()).path("error");
        assertThat(refused.path("code").asString()).isEqualTo("MISSING_REQUIRED");
        assertThat(refused.path("details").valueStream())
                .extracting(
                        d -> lineNo(d.path("lineId").asString()) + " " + d.path("field").asString())
                .containsExactly(
                        "1 erpItemCode",
                        "2 specs",
                        "2 requestedQty",
                        "2 requestedUom",
                        "2 requestedDeliveryDate",
                        "2 erpItemCode");
    }

    private int lineNo(String id) {
        return jdbc.sql(
                        "SELECT line_no FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid")
                .param(id)
                .query(Integer.class)
                .single();
    }

    @Test
    void anAnswerChangesOnlyItsLineAndKeepsConfirmedValues() {
        save(1, BOLT, VALVE);
        String bolt = row(1);
        String valve =
                jdbc.sql(
                                "SELECT purchase_request_line_id::text FROM venfit.purchase_request_line WHERE purchase_request_id = ? AND line_no = 2")
                        .param(draft)
                        .query(String.class)
                        .single();
        assertThat(
                        save(
                                2,
                                """
                                {"purchaseRequestLineId":"%s","lineNo":2,"rawText":"DN30 3개요","itemName":" ","specs":{"specList":[{"specName":"구경","unit":"mm","value":30}]},
                                 "requestedQty":3,"requestedUom":"EA","missingFields":["requestedDeliveryDate"]}\
                                """
                                        .formatted(valve)))
                .isEqualTo("200 3");
        assertThat(line(2))
                .isEqualTo(
                        "밸브도요|밸브|3.000|EA|-|{requestedDeliveryDate,erpItemCode}|NEEDS_ANSWER|-|-");
        assertThat(row(1)).isEqualTo(bolt);

        // 품목행 ID를 모르면 lineNo로 가리킨다. 빈 값과 빠진 규격은 저장한 값을 지우지 않는다.
        assertThat(
                        save(
                                3,
                                """
                                {"lineNo":2,"rawText":"재질은 황동","specs":{"category":[],"specList":[{"specName":"재질","categorical":"황동"},{"specName":"구경","value":null}]},
                                 "requestedDeliveryDate":"2027-02-01","missingFields":["requestedQty"]}\
                                """))
                .isEqualTo("200 4");
        assertThat(line(2))
                .isEqualTo("밸브도요|밸브|3.000|EA|2027-02-01|{erpItemCode}|ITEM_LOOKUP_WAIT|-|-");
        assertThat(specs(2)).contains("황동", "구경", "30", "mm");
        assertThat(row(1)).isEqualTo(bolt);
        assertThat(request()).isEqualTo("ANSWER_WAIT 4");
    }

    /** 품목 확정(U-014)이 끝난 행. 무엇을 바꾸는지에 따라 이전 품목코드와 환산값을 버린다. */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "\"requestedDeliveryDate\":\"2027-03-01\" | READY            | M8-1 | 200.000 | CONFIRM_WAIT",
                "\"requestedQty\":\"200\"                 | READY            | M8-1 | 200.000 | CONFIRM_WAIT",
                "\"specs\":{\"specList\":[{\"specName\":\"호칭\",\"value\":8}]} | READY | M8-1 | 200.000 | CONFIRM_WAIT",
                "\"specs\":{\"specList\":[{\"specName\":\"호칭\",\"value\":\"8.0\"}]} | READY | M8-1 | 200.000 | CONFIRM_WAIT",
                "\"specs\":{\"specList\":[{\"specName\":\"재질\",\"categorical\":\"SUS304\"}]} | READY | M8-1 | 200.000 | CONFIRM_WAIT",
                "\"requestedQty\":\"300\"                 | NEEDS_ANSWER     | M8-1 | -       | ANSWER_WAIT",
                "\"requestedUom\":\"BOX\"                 | NEEDS_ANSWER     | M8-1 | -       | ANSWER_WAIT",
                "\"itemName\":\"너트\"                    | NEEDS_ANSWER     | -    | -       | ANSWER_WAIT",
                "\"specs\":{\"specList\":[{\"specName\":\"호칭\",\"value\":10}]} | ITEM_LOOKUP_WAIT | - | - | ANSWER_WAIT"
            })
    void changedItemOrQuantityDropsTheOldCodeAndConversion(
            String change, String state, String code, String qty, String status) {
        save(1, BOLT);
        confirm();
        assertThat(save(2, "{\"lineNo\":1,\"rawText\":\"x\",\"missingFields\":[]," + change + "}"))
                .isEqualTo("200 3");
        assertThat(line(1)).endsWith("|" + state + "|" + code + "|" + qty);
        assertThat(count("conversion_evidence IS NOT NULL")).isEqualTo("-".equals(qty) ? 0 : 1);
        assertThat(count("item_lookup_ref IS NOT NULL")).isEqualTo("-".equals(code) ? 0 : 1);
        assertThat(reconfirm(1).contains("erpItemCode"))
                .isEqualTo(!"-".equals(code) && "-".equals(qty));
        assertThat(count("hold_reason IS NOT NULL")).isZero();
        assertThat(request()).isEqualTo(status + " 3");
    }

    @Test
    void oneSideOfARangeKeepsTheOther() {
        String line =
                "{\"lineNo\":1,\"rawText\":\"x\",\"missingFields\":[],\"specs\":{\"specList\":[{\"specName\":\"압력\",%s}]}}";
        save(1, line.formatted("\"unit\":\"bar\",\"minValue\":10,\"maxValue\":20"));
        save(2, line.formatted("\"maxValue\":30"));
        assertThat(specs(1)).contains("\"minValue\": 10", "\"maxValue\": 30", "\"unit\": \"bar\"");
        // 단위가 바뀌면 두 경계를 모두 받는다
        save(3, line.formatted("\"unit\":\"MPa\",\"minValue\":1,\"maxValue\":2"));
        assertThat(specs(1)).contains("\"minValue\": 1", "\"maxValue\": 2", "\"unit\": \"MPa\"");
        save(4, line.formatted("\"value\":1"));
        assertThat(specs(1)).contains("\"value\": 1").doesNotContain("maxValue");
    }

    @Test
    void reversedRangeIsRejected() {
        String line =
                "{\"lineNo\":%d,\"rawText\":\"x\",\"missingFields\":[],\"specs\":{\"specList\":[{\"specName\":\"압력\",%s}]}}";
        save(1, line.formatted(1, "\"minValue\":10,\"maxValue\":20"));
        String before = all();
        for (String bad :
                List.of(
                        line.formatted(1, "\"minValue\":25"),
                        line.formatted(1, "\"maxValue\":\"9.5\""),
                        line.formatted(2, "\"minValue\":3,\"maxValue\":2"))) {
            assertThat(save(2, bad)).as(bad).isEqualTo("422 VALIDATION_FAILED");
        }
        assertThat(all()).isEqualTo(before);
        assertThat(save(2, line.formatted(1, "\"minValue\":20"))).isEqualTo("200 3");
    }

    @Test
    void resendingTheSameSpecsDoesNotFillTheMissingOnes() {
        String line =
                "{\"lineNo\":1,\"rawText\":\"x\",\"missingFields\":[%s],\"specs\":{\"specList\":[{\"specName\":\"구경\",\"value\":%d}]}}";
        save(1, line.formatted("\"specs\"", 30));
        save(2, line.formatted("", 30));
        assertThat(line(1)).contains("{itemName,specs,");
        // 이미 있던 규격의 값만 바꿔도 빠진 규격은 그대로다
        save(3, line.formatted("", 40));
        assertThat(line(1)).contains("{itemName,specs,");
        save(4, line.formatted("", 40).replace("구경", "재질"));
        assertThat(line(1)).doesNotContain("specs");
    }

    @Test
    void addingOnlyACategoryDoesNotFillTheMissingSpecs() {
        save(1, VALVE);
        String category =
                "{\"lineNo\":2,\"rawText\":\"x\",\"missingFields\":[],\"specs\":{\"category\":[\"%s\"]}}";
        for (int version : List.of(2, 3)) {
            assertThat(save(version, category.formatted("배관" + version)))
                    .isEqualTo("200 " + (version + 1));
            assertThat(line(2)).contains("|{specs,");
            assertThat(specs(2)).contains("배관" + version);
        }
    }

    @Test
    void fillingTheMissingNameKeepsSpecsCategoryAndTerm() {
        save(
                1,
                """
                {"lineNo":1,"rawText":"x","itemName":null,"specs":{"category":["배관"],"specList":[{"specName":"구경","unit":"mm","value":30}]},"missingFields":["itemName"]}\
                """);
        UUID term =
                jdbc.sql(
                                "UPDATE venfit.purchase_request_line SET term_id = gen_random_uuid(), erp_item_code = 'M8-1' WHERE purchase_request_id = ? RETURNING term_id")
                        .param(draft)
                        .query(UUID.class)
                        .single();
        save(
                2,
                """
                {"lineNo":1,"rawText":"x","itemName":"밸브","specs":{"specList":[{"specName":"재질","categorical":"황동"}]},"missingFields":[]}\
                """);
        assertThat(line(1)).startsWith("x|밸브|").endsWith("|-|-");
        assertThat(specs(1)).contains("배관", "구경", "30", "mm", "재질", "황동");
        assertThat(count("term_id = '" + term + "'")).isEqualTo(1);
    }

    @Test
    void fillingOnlyTheMissingNameDropsTheCodeAndKeepsSpecsMissing() {
        String line =
                "{\"lineNo\":1,\"rawText\":\"x\",\"itemName\":%s,\"requestedQty\":3,\"requestedUom\":\"EA\",\"requestedDeliveryDate\":\"2027-02-01\",\"missingFields\":[%s]}";
        save(1, line.formatted("null", "\"itemName\",\"specs\""));
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET erp_item_code = 'M8-1' WHERE purchase_request_id = ?")
                .param(draft)
                .update();
        save(2, line.formatted("\"밸브\"", ""));
        assertThat(line(1))
                .isEqualTo("x|밸브|3.000|EA|2027-02-01|{specs,erpItemCode}|NEEDS_ANSWER|-|-");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"1\"", " 1 ", " \"1\" "})
    void ifMatchMayBeQuotedOrPadded(String ifMatch) {
        assertThat(save(ifMatch, 2, BOLT)).isEqualTo("409 VERSION_MISMATCH");
        assertThat(save(ifMatch, 1, BOLT)).isEqualTo("200 2");
        assertThat(save(ifMatch, 1, BOLT)).isEqualTo("409 VERSION_MISMATCH");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"1", "1\"", "\"\"1\"\"", "\"", ""})
    void ifMatchWithUnpairedQuotesIsRejected(String ifMatch) {
        assertThat(save(ifMatch, 1, BOLT)).isEqualTo("409 VERSION_MISMATCH");
    }

    @Test
    void aChangedItemKeepsItsOldValuesToReconfirmUntilNewOnesCome() {
        save(1, BOLT, VALVE);
        assertThat(reconfirm(1)).isEqualTo("{}");
        confirm();
        // 품목이 그대로면 생기지 않는다
        save(2, change("\"itemName\":\"볼트\",\"requestedQty\":300"));
        assertThat(reconfirm(1)).isEqualTo("{erpItemCode}");
        save(3, change("\"itemName\":\"너트\""));
        assertThat(reconfirm(1)).isEqualTo("{specs,requestedQty,requestedUom}");
        assertThat(line(1)).contains("|{erpItemCode}|NEEDS_ANSWER|");
        // 저장만 하거나 같은 값을 되보내면 남는다
        save(4, change("\"requestedDeliveryDate\":\"2027-03-01\""));
        save(
                5,
                change(
                        "\"requestedQty\":300,\"requestedUom\":\"EA\",\"specs\":{\"specList\":[{\"specName\":\"호칭\",\"value\":\"8.0\"}]}"));
        assertThat(reconfirm(1)).isEqualTo("{specs,requestedQty,requestedUom}");
        // 거절된 값은 풀지 않고, 받아들인 새 값만 푼다
        assertThat(save(6, change("\"requestedQty\":0"))).isEqualTo("422 VALIDATION_FAILED");
        assertThat(reconfirm(1)).isEqualTo("{specs,requestedQty,requestedUom}");
        save(6, change("\"requestedQty\":40"));
        assertThat(reconfirm(1)).isEqualTo("{specs,requestedUom}");
        save(7, change("\"requestedUom\":\"BOX\""));
        assertThat(reconfirm(1)).isEqualTo("{specs}");
        // 이전 규격이나 단위가 하나라도 남으면 규격은 아직이다
        save(8, change("\"specs\":{\"specList\":[{\"specName\":\"재질\",\"categorical\":\"황동\"}]}"));
        save(9, change("\"specs\":{\"specList\":[{\"specName\":\"호칭\",\"value\":10}]}"));
        assertThat(reconfirm(1)).isEqualTo("{specs}");
        save(
                10,
                change(
                        "\"specs\":{\"specList\":[{\"specName\":\"호칭\",\"unit\":\"mm\",\"value\":12},{\"specName\":\"재질\",\"categorical\":\"SUS316\"}]}"));
        assertThat(reconfirm(1)).isEqualTo("{}");
        assertThat(line(1)).contains("|{erpItemCode}|ITEM_LOOKUP_WAIT|");
    }

    @Test
    void onlyValuesGivenWithTheNewItemNeedNoReconfirmation() {
        save(1, BOLT);
        save(
                2,
                change(
                        "\"itemName\":\"너트\",\"requestedQty\":7,\"requestedUom\":\"BOX\",\"specs\":{\"specList\":[{\"specName\":\"호칭\",\"unit\":\"mm\",\"value\":10}]}"));
        // 답하지 않은 재질은 지우지 않고 재확인으로 남긴다
        assertThat(specs(1)).contains("SUS304", "체결");
        assertThat(unconfirmed(1)).isEqualTo("{\"재질\": [\"categorical\"]}");
        assertThat(reconfirm(1)).isEqualTo("{specs}");
        save(3, specList("{\"specName\":\"재질\",\"categorical\":\"황동\"}"));
        assertThat(reconfirm(1)).isEqualTo("{}");
        // 분류만 함께 오면 이전 규격은 그대로 남아 재확인할 값이다
        save(4, change("\"itemName\":\"와셔\",\"specs\":{\"category\":[\"체결\"]}"));
        assertThat(specs(1)).contains("호칭", "10");
        assertThat(reconfirm(1)).isEqualTo("{specs,requestedQty,requestedUom}");
        // 값이 없던 항목은 재확인이 아니라 누락이다
        save(5, VALVE);
        save(6, VALVE.replace("밸브\"", "장갑\""));
        assertThat(reconfirm(2)).isEqualTo("{}");
        assertThat(line(2)).contains("|{specs,requestedQty,");
    }

    /** 품목이 다시 확정돼도(U-014) 재확인할 항목이 남으면 제출할 수 있는 상태가 되지 않는다. */
    @Test
    void remainingReconfirmationKeepsTheRequestWaiting() {
        save(1, BOLT, BOLT.replace("\"lineNo\":1", "\"lineNo\":2"));
        confirm();
        String mark =
                "UPDATE venfit.purchase_request_line SET reconfirm_fields = ?::text[] WHERE purchase_request_id = ? AND line_no = 2";
        jdbc.sql(mark).params("{requestedQty}", draft).update();
        save(2, change("\"requestedDeliveryDate\":\"2027-03-01\""));
        assertThat(line(1)).contains("|{}|READY|");
        assertThat(line(2)).contains("|{}|READY|");
        assertThat(request()).isEqualTo("ANSWER_WAIT 3");
        jdbc.sql(mark).params("{}", draft).update();
        save(3, change("\"requestedDeliveryDate\":\"2027-03-02\""));
        assertThat(request()).isEqualTo("CONFIRM_WAIT 4");
    }

    @Test
    void aStaleHoldReasonGoesWithTheOldQuantity() {
        save(1, BOLT);
        confirm();
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET erp_qty = NULL, line_status = 'QTY_HOLD', hold_reason = 'INEXACT_CONVERSION' WHERE purchase_request_id = ?")
                .param(draft)
                .update();
        save(2, change("\"requestedDeliveryDate\":\"2027-03-01\""));
        save(3, change("\"requestedQty\":\"200.0\",\"requestedUom\":\" EA \""));
        assertThat(count("hold_reason = 'INEXACT_CONVERSION'")).isEqualTo(1);
        assertThat(line(1)).contains("|QTY_HOLD|M8-1|");
        assertThat(reconfirm(1)).isEqualTo("{}");
        save(4, change("\"requestedQty\":300"));
        assertThat(count("hold_reason IS NOT NULL")).isZero();
        // 같은 수량을 다시 보내거나 이전 수량으로 되돌려도 코드 재확정은 남는다
        for (String qty : List.of("300.0", "200")) {
            assertThat(line(1)).contains("|{}|NEEDS_ANSWER|M8-1|-");
            assertThat(reconfirm(1)).isEqualTo("{erpItemCode}");
            save(qty.equals("200") ? 6 : 5, change("\"requestedQty\":" + qty));
        }
        assertThat(line(1)).contains("|{}|NEEDS_ANSWER|M8-1|-");
        assertThat(request()).isEqualTo("ANSWER_WAIT 7");
    }

    /** 품목을 바꾼 뒤 규격을 나눠 답하면, 새 값을 받은 규격만 미확인 기록에서 빠진다. */
    @Test
    void specsAnsweredOverSeveralSavesAreAllConfirmed() {
        resumePoint("{\"lineNo\":1,\"field\":\"specs\"}");
        String kept = "{\"field\": \"specs\", \"lineNo\": 1%s}";
        save(1, BOLT);
        assertThat(resumePoint()).isEqualTo(kept.formatted(""));
        save(2, change("\"itemName\":\"너트\",\"requestedQty\":7,\"requestedUom\":\"BOX\""));
        assertThat(unconfirmed(1))
                .isEqualTo("{\"재질\": [\"categorical\"], \"호칭\": [\"unit\", \"value\"]}");
        String size = specList("{\"specName\":\"호칭\",\"unit\":\"mm\",\"value\":10}");
        save(3, size);
        String before = all();
        assertThat(save(4, specList("{\"specName\":\"재질\",\"value\":[1]}")))
                .isEqualTo("422 VALIDATION_FAILED");
        assertThat(all()).isEqualTo(before);
        // 같은 값이 다시 오거나 다른 항목만 저장하면 남는다
        save(4, size);
        save(5, specList("{\"specName\":\"재질\",\"categorical\":\" SUS304\"}"));
        save(6, change("\"requestedDeliveryDate\":\"2027-03-01\""));
        assertThat(unconfirmed(1)).isEqualTo("{\"재질\": [\"categorical\"]}");
        assertThat(reconfirm(1)).isEqualTo("{specs}");
        save(7, specList("{\"specName\":\"재질\",\"categorical\":\"황동\"}"));
        assertThat(reconfirm(1)).isEqualTo("{}");
        assertThat(line(1)).contains("|{erpItemCode}|ITEM_LOOKUP_WAIT|");
        assertThat(resumePoint()).isEqualTo(kept.formatted(""));

        // 품목을 다시 바꾸면 확인했던 규격도 새로 확인한다
        save(8, change("\"itemName\":\"와셔\""));
        save(9, size.replace("10", "12"));
        save(10, change("\"itemName\":\"밸브\""));
        assertThat(unconfirmed(1))
                .isEqualTo("{\"재질\": [\"categorical\"], \"호칭\": [\"unit\", \"value\"]}");
        assertThat(resumePoint()).startsWith("{\"field\": \"specs\", \"lineNo\": 1, ");
    }

    @Test
    void aRangeAnsweredOneSideAtATimeIsConfirmed() {
        String range = "{\"specName\":\"압력\",%s}";
        save(1, specList(range.formatted("\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20")));
        save(2, change("\"itemName\":\"펌프\""));
        assertThat(reconfirm(1)).isEqualTo("{}");
        save(3, change("\"itemName\":\"밸브\""));
        save(4, specList(range.formatted("\"unit\":\"bar\",\"minValue\":5")));
        assertThat(unconfirmed(1)).isEqualTo("{\"압력\": [\"maxValue\"]}");
        assertThat(reconfirm(1)).isEqualTo("{specs}");
        save(5, specList(range.formatted("\"maxValue\":30")));
        assertThat(reconfirm(1)).isEqualTo("{}");
        assertThat(resumePoint()).isNull();
    }

    /** 같은 규격에서 바뀐 값이 있으면 함께 보낸 부분까지 확인된다. 표기만 다르면 바뀐 것이 아니다. */
    @Test
    void aChangedRangeConfirmsOnlyThePartsSentWithIt() {
        String range = "{\"specName\":\"압력\",%s}";
        String material = "{\"specName\":\"재질\",\"categorical\":\"황동\"}";
        save(
                1,
                specList(
                        range.formatted("\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20")
                                + ","
                                + material));
        save(2, change("\"itemName\":\"펌프\""));
        save(3, change("\"itemName\":\"너트\""));
        String every =
                "{\"압력\": [\"maxValue\", \"minValue\", \"unit\"], \"재질\": [\"categorical\"]}";
        assertThat(unconfirmed(1)).isEqualTo(every);
        save(
                4,
                specList(
                        range.formatted(
                                "\"unit\":\"bar\",\"minValue\":1.0,\"maxValue\":\"20.0\"")));
        assertThat(unconfirmed(1)).isEqualTo(every);
        save(5, specList(range.formatted("\"minValue\":5")));
        assertThat(unconfirmed(1))
                .isEqualTo("{\"압력\": [\"maxValue\", \"unit\"], \"재질\": [\"categorical\"]}");
        save(6, change("\"itemName\":\"밸브\""));
        save(7, specList(range.formatted("\"unit\":\"bar\",\"minValue\":6,\"maxValue\":20")));
        assertThat(unconfirmed(1)).isEqualTo("{\"재질\": [\"categorical\"]}");
        assertThat(reconfirm(1)).contains("specs");
    }

    /** 품목 변경과 규격 답이 한 요청에 와도, 품목을 먼저 바꾸고 다음 턴에 답한 것과 결과가 같다. */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            quoteCharacter = '`',
            value = {
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"minValue\":5} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":5,\"maxValue\":20} | {\"압력\":[\"maxValue\",\"unit\"]}",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"maxValue\":30} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":30} | {\"압력\":[\"minValue\",\"unit\"]}",
                "{\"specName\":\"압력\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"unit\":\"bar\"} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"압력\":[\"maxValue\",\"minValue\"]}",
                "{\"specName\":\"압력\",\"value\":8} | {\"specName\":\"압력\",\"unit\":\"bar\"} | {\"specName\":\"압력\",\"unit\":\"bar\",\"value\":8} | {\"압력\":[\"value\"]}",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"unit\":\" bar \"} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"압력\":[\"maxValue\",\"minValue\",\"unit\"]}",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"unit\":\" \",\"value\":\"\"} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"압력\":[\"maxValue\",\"minValue\",\"unit\"]}",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"value\":8} | {\"specName\":\"압력\",\"minValue\":5} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":5} | {\"압력\":[\"unit\"]}",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"value\":8} | {\"specName\":\"압력\",\"unit\":\"bar\",\"value\":8} | {\"압력\":[\"unit\"]}",
                "{\"specName\":\"재질\",\"categorical\":\"황동\"} | {\"specName\":\"재질\",\"categorical\":\"청동\"} | {\"specName\":\"재질\",\"categorical\":\"청동\"} | -",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"unit\":\"MPa\",\"minValue\":2,\"maxValue\":3} | {\"specName\":\"압력\",\"unit\":\"MPa\",\"minValue\":2,\"maxValue\":3} | -",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1} | {\"specName\":\"압력\",\"unit\":\"MPa\",\"minValue\":5} | {\"specName\":\"압력\",\"unit\":\"MPa\",\"minValue\":5} | -",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"value\":8} | {\"specName\":\"압력\",\"unit\":\"MPa\",\"minValue\":5} | {\"specName\":\"압력\",\"unit\":\"MPa\",\"minValue\":5} | -",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"unit\":\"MPa\",\"value\":2} | {\"specName\":\"압력\",\"unit\":\"MPa\",\"value\":2} | -",
                "{\"specName\":\"압력\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":5} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":5,\"maxValue\":20} | {\"압력\":[\"maxValue\"]}",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"압력\":[\"maxValue\",\"minValue\",\"unit\"]}",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":5,\"maxValue\":20} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":5,\"maxValue\":20} | -",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20},{\"specName\":\"재질\",\"categorical\":\"황동\"} | {\"specName\":\"압력\",\"minValue\":5} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":5,\"maxValue\":20},{\"specName\":\"재질\",\"categorical\":\"황동\"} | {\"압력\":[\"maxValue\",\"unit\"],\"재질\":[\"categorical\"]}",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20},{\"specName\":\"재질\",\"categorical\":\"황동\"} | {\"specName\":\"재질\",\"categorical\":\"청동\"} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20},{\"specName\":\"재질\",\"categorical\":\"청동\"} | {\"압력\":[\"maxValue\",\"minValue\",\"unit\"]}",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20},{\"specName\":\"재질\",\"categorical\":\"황동\"} | {\"specName\":\"구경\",\"value\":30} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20},{\"specName\":\"재질\",\"categorical\":\"황동\"},{\"specName\":\"구경\",\"value\":30} | {\"압력\":[\"maxValue\",\"minValue\",\"unit\"],\"재질\":[\"categorical\"]}",
                "{\"specName\":\"압력\",\"minValue\":1,\"maxValue\":20},{\"specName\":\"재질\",\"categorical\":\"황동\"} | {\"specName\":\"압력\",\"unit\":\"bar\"},{\"specName\":\"재질\",\"categorical\":\"청동\"} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20},{\"specName\":\"재질\",\"categorical\":\"청동\"} | {\"압력\":[\"maxValue\",\"minValue\"]}",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20},{\"specName\":\"재질\",\"categorical\":\"황동\"} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":5,\"maxValue\":20},{\"specName\":\"재질\",\"categorical\":\"청동\"} | {\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":5,\"maxValue\":20},{\"specName\":\"재질\",\"categorical\":\"청동\"} | -"
            })
    void specsSentWithTheNewItemEndUpAsIfAnsweredLater(
            String stored, String answer, String merged, String left) {
        String other = "\"itemName\":\"밸브\",\"requestedQty\":7,\"requestedUom\":\"BOX\"";
        String specs = "\"specs\":{\"specList\":[" + answer + "]}";
        String first =
                change(
                        "\"itemName\":\"펌프\",\"requestedQty\":3,\"requestedUom\":\"EA\",\"requestedDeliveryDate\":\"2027-01-20\",\"specs\":{\"category\":[\"배관\"],\"specList\":["
                                + stored
                                + "]}");
        // 1번 행은 두 턴에 나눠, 2번 행은 한 번에 답한다
        save(1, first, second(first));
        save(2, change(other));
        assertThat(save(3, change(specs), second(change(other + "," + specs)))).isEqualTo("200 4");
        for (int number : List.of(1, 2)) {
            assertThat(json.readTree(specs(number)))
                    .as("규격 %d", number)
                    .isEqualTo(
                            json.readTree("{\"category\":[\"배관\"],\"specList\":[" + merged + "]}"));
            String record = unconfirmed(number);
            assertThat(record == null ? "-" : record.replace(" ", ""))
                    .as("미확인 %d", number)
                    .isEqualTo(left);
            assertThat(reconfirm(number)).isEqualTo("-".equals(left) ? "{}" : "{specs}");
            assertThat(line(number))
                    .contains(
                            "|{erpItemCode}|"
                                    + ("-".equals(left) ? "ITEM_LOOKUP_WAIT" : "NEEDS_ANSWER")
                                    + "|");
        }
        assertThat(request()).isEqualTo("ANSWER_WAIT 4");
        assertThat(submit(4)).isEqualTo("422 MISSING_REQUIRED");
        // 품목이 다시 확정돼도(U-014) 미확인 규격이 남으면 제출할 수 없다
        confirm();
        save(4, change("\"requestedDeliveryDate\":\"2027-03-01\""));
        if ("-".equals(left)) {
            assertThat(request()).isEqualTo("CONFIRM_WAIT 5");
        } else {
            assertThat(request()).isEqualTo("ANSWER_WAIT 5");
            assertThat(submit(5)).isEqualTo("422 MISSING_REQUIRED");
        }
    }

    /** 저장된 값의 뜻이 바뀌거나 어느 규격의 단위인지 모르는 답은, 품목이 바뀌었든 그대로든 거절하고 아무것도 바꾸지 않는다. */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            quoteCharacter = '`',
            value = {
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"unit\":\"MPa\",\"minValue\":5}",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"unit\":\"MPa\",\"maxValue\":2}",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"maxValue\":20} | {\"specName\":\"압력\",\"unit\":\"MPa\",\"minValue\":1}",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"unit\":\"MPa\"}",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20},{\"specName\":\"재질\",\"categorical\":\"황동\"} | {\"specName\":\"압력\",\"unit\":\"MPa\"},{\"specName\":\"재질\",\"categorical\":\"청동\"}",
                "{\"specName\":\"재질\",\"categorical\":\"황동\"} | {\"specName\":\"압력\",\"unit\":\"bar\"}",
                "{\"specName\":\"압력\",\"minValue\":1,\"maxValue\":20} | {\"specName\":\"압력\",\"minValue\":5},{\"specName\":\"압력\",\"unit\":\"bar\"}"
            })
    void aUnitThatDoesNotFitTheStoredSpecIsRejected(String stored, String answer) {
        String item = "\"itemName\":\"밸브\"";
        String specs = "\"specs\":{\"specList\":[" + answer + "]}";
        String first = change("\"itemName\":\"펌프\",\"specs\":{\"specList\":[" + stored + "]}");
        save(1, first, second(first));
        save(2, change(item));
        String before = all();
        for (String bad :
                List.of(change(specs), second(change(specs)), second(change(item + "," + specs)))) {
            assertThat(save(3, bad)).as(bad).isEqualTo("422 VALIDATION_FAILED");
            assertThat(all()).isEqualTo(before);
        }
    }

    @Test
    void aCategorySentWithTheNewItemEndsUpAsIfSentLater() {
        String item = "\"itemName\":\"밸브\"";
        String specs =
                "\"specs\":{\"category\":[\"배관\"],\"specList\":[{\"specName\":\"호칭\",\"value\":10}]}";
        save(1, BOLT, second(BOLT));
        save(2, change(item));
        save(3, change(specs), second(change(item + "," + specs)));
        assertThat(specs(1)).contains("배관", "SUS304").doesNotContain("체결").isEqualTo(specs(2));
        assertThat(unconfirmed(1))
                .isEqualTo("{\"재질\": [\"categorical\"], \"호칭\": [\"unit\"]}")
                .isEqualTo(unconfirmed(2));
        assertThat(line(1)).isEqualTo(line(2));
        assertThat(reconfirm(1)).isEqualTo(reconfirm(2));
    }

    @Test
    void aNewItemWithABoundPastTheOldRangeIsRejected() {
        String range = "{\"specName\":\"압력\",%s}";
        save(1, specList(range.formatted("\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20")));
        save(2, change("\"itemName\":\"펌프\""));
        String before = all();
        String reversed = range.formatted("\"minValue\":30");
        assertThat(
                        save(
                                3,
                                change(
                                        "\"itemName\":\"밸브\",\"specs\":{\"specList\":["
                                                + reversed
                                                + "]}")))
                .isEqualTo("422 VALIDATION_FAILED");
        assertThat(all()).isEqualTo(before);
    }

    @Test
    void aDeletedLineLosesOnlyItsOwnRecord() {
        save(1, BOLT, BOLT.replace("\"lineNo\":1", "\"lineNo\":2"));
        String other = change("\"itemName\":\"너트\"").replace("\"lineNo\":1", "\"lineNo\":2");
        save(2, change("\"itemName\":\"너트\""), other);
        String record = unconfirmed(1);
        String deleted = lineId(2);
        assertThat(resumePoint()).contains(deleted);
        jdbc.sql(
                        "DELETE FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid")
                .param(deleted)
                .update();
        save(3, change("\"requestedDeliveryDate\":\"2027-03-01\""));
        assertThat(resumePoint()).doesNotContain(deleted);
        assertThat(unconfirmed(1)).isEqualTo(record);
    }

    /** 미확인 기록이 생기기 전에 저장된 재확인. */
    @Test
    void reconfirmationWithoutARecordCoversEverySpec() {
        save(1, BOLT);
        save(2, change("\"itemName\":\"너트\",\"requestedQty\":7,\"requestedUom\":\"BOX\""));
        resumePoint(null);
        save(3, specList("{\"specName\":\"재질\",\"categorical\":\"황동\"}"));
        assertThat(unconfirmed(1)).isEqualTo("{\"호칭\": [\"unit\", \"value\"]}");
        assertThat(reconfirm(1)).isEqualTo("{specs}");
        // 재확인할 규격 값이 없으면 확인된 것이 아니라 누락이다
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET specs = NULL WHERE purchase_request_id = ?")
                .param(draft)
                .update();
        save(4, change("\"requestedDeliveryDate\":\"2027-03-01\""));
        assertThat(reconfirm(1)).isEqualTo("{}");
        assertThat(line(1)).contains("|{specs,erpItemCode}|NEEDS_ANSWER|");
    }

    @Test
    void missingSpecsStayMissingUntilAnswered() {
        save(1, VALVE);
        String rest =
                "{\"lineNo\":2,\"rawText\":\"x\",\"requestedQty\":3,\"requestedUom\":\"EA\",\"requestedDeliveryDate\":\"2027-02-01\",\"missingFields\":[]%s}";
        save(2, rest.formatted(""));
        assertThat(line(2)).contains("|{specs,erpItemCode}|NEEDS_ANSWER|");
        save(3, rest.formatted(",\"specs\":{\"specList\":[{\"specName\":\"구경\",\"value\":30}]}"));
        assertThat(line(2)).contains("|{erpItemCode}|ITEM_LOOKUP_WAIT|");
        save(4, VALVE);
        save(5, rest.formatted(",\"itemName\":\"장갑\""));
        // 품목이 바뀌었으니 남은 규격은 누락이 아니라 재확인 대상이다
        assertThat(line(2)).contains("|{erpItemCode}|NEEDS_ANSWER|");
        assertThat(reconfirm(2)).isEqualTo("{specs,requestedQty,requestedUom}");
    }

    @Test
    void missingSpecsWaitInReconfirmationAndComeBackWhenTold() {
        save(
                1,
                BOLT.replace("[]}", "[\"specs\"]}")
                        .replace("{\"specName\":\"호칭\",\"unit\":\"mm\",\"value\":8},", ""));
        save(2, change("\"itemName\":\"밸브\",\"specs\":{\"category\":[\"배관\"]}"));
        assertThat(line(1)).contains("|{erpItemCode}|NEEDS_ANSWER|");
        assertThat(reconfirm(1)).isEqualTo("{specs,requestedQty,requestedUom}");
        assertThat(request()).isEqualTo("ANSWER_WAIT 3");
        // 재확인 중에 누락을 받아도 두 열에 함께 두지 않는다
        String told =
                change("\"requestedDeliveryDate\":\"2027-03-01\"").replace("[]", "[\"specs\"]");
        save(3, told);
        assertThat(line(1)).contains("|{erpItemCode}|NEEDS_ANSWER|");
        save(
                4,
                change(
                                "\"requestedQty\":3,\"requestedUom\":\"BOX\",\"specs\":{\"specList\":[{\"specName\":\"재질\",\"categorical\":\"황동\"}]}")
                        .replace("\"missingFields\":[]", "\"missingFields\":[\"specs\"]"));
        assertThat(reconfirm(1)).isEqualTo("{}");
        assertThat(line(1)).contains("|{specs,erpItemCode}|NEEDS_ANSWER|");
        assertThat(request()).isEqualTo("ANSWER_WAIT 5");
        // 품목이 그대로면 다른 항목이나 있던 규격만 보완해도 누락이 남는다
        save(
                5,
                change(
                        "\"requestedQty\":4,\"specs\":{\"specList\":[{\"specName\":\"재질\",\"categorical\":\"청동\"}]}"));
        assertThat(line(1)).contains("|{specs,erpItemCode}|NEEDS_ANSWER|");
        save(6, change("\"specs\":{\"specList\":[{\"specName\":\"구경\",\"value\":30}]}"));
        assertThat(line(1)).contains("|{erpItemCode}|ITEM_LOOKUP_WAIT|");
    }

    @Test
    void missingSpecsWithNothingToReconfirmStayMissingOnANewItem() {
        save(1, VALVE);
        save(2, "{\"lineNo\":2,\"rawText\":\"x\",\"itemName\":\"장갑\",\"missingFields\":[]}");
        assertThat(line(2)).contains("|{specs,requestedQty,");
        assertThat(reconfirm(2)).isEqualTo("{}");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"value\":{\"a\":1}",
                "\"value\":[10]",
                "\"minValue\":{\"a\":1}",
                "\"categorical\":{\"a\":1}",
                "\"value\":10,\"categorical\":\"M10\"",
                "\"value\":10,\"maxValue\":12",
                "\"minValue\":10,\"categorical\":\"M10\"",
                "\"minValue\":true,\"maxValue\":12",
                "\"minValue\":10,\"maxValue\":\"12mm\"",
                "\"maxValue\":false",
                "\"value\":[]",
                "\"value\":{}",
                "\"minValue\":[],\"maxValue\":12",
                "\"minValue\":1,\"maxValue\":{}",
                "\"categorical\":[]",
                "\"value\":10,\"categorical\":{}",
                "\"value\":10,\"unit\":[]",
                "\"value\":10,\"unit\":{}"
            })
    void malformedSpecValueIsRejectedAndKeepsTheReconfirmation(String value) {
        save(1, BOLT);
        save(2, change("\"itemName\":\"너트\""));
        String before = all();
        assertThat(
                        save(
                                3,
                                change(
                                        "\"specs\":{\"specList\":[{\"specName\":\"호칭\","
                                                + value
                                                + "}]}")))
                .isEqualTo("422 VALIDATION_FAILED");
        assertThat(all()).isEqualTo(before);
    }

    /** 보낸 경계가 숫자여도 저장된 반대쪽 경계가 숫자가 아니면 합친 범위를 받지 않는다. */
    @Test
    void aStoredBoundThatIsNotANumberIsNotMerged() {
        save(1, BOLT);
        save(2, change("\"itemName\":\"너트\""));
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET specs = '{\"specList\":[{\"specName\":\"압력\",\"minValue\":true}]}' WHERE purchase_request_id = ?")
                .param(draft)
                .update();
        String before = all();
        String range = "\"specs\":{\"specList\":[{\"specName\":\"압력\",%s\"maxValue\":12}]}";
        assertThat(save(3, change(range.formatted("")))).isEqualTo("422 VALIDATION_FAILED");
        assertThat(all()).isEqualTo(before);
        assertThat(save(3, change(range.formatted("\"minValue\":10,")))).isEqualTo("200 4");
        assertThat(reconfirm(1)).isEqualTo("{requestedQty,requestedUom}");
    }

    /** 이름이 같으면 어느 규격의 답인지 알 수 없어, 새 행이든 있던 행이든 거절하고 아무것도 바꾸지 않는다. */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            quoteCharacter = '`',
            value = {
                "{\"specName\":\"재질\",\"categorical\":\"황동\"},{\"specName\":\"재질\",\"categorical\":\"고무\"}",
                "{\"specName\":\"재질\",\"categorical\":\"황동\"},{\"specName\":\" 재질 \",\"categorical\":\"고무\"}",
                "{\"specName\":\"재질\",\"categorical\":\"황동\"},{\"specName\":\"재질\",\"categorical\":\"황동\"}",
                "{\"specName\":\"재질\",\"categorical\":\"황동\"},{\"specName\":\"재질\",\"value\":null}"
            })
    void aSpecNameSentTwiceForALineIsRejected(String twice) {
        save(1, BOLT);
        String before = all();
        String line = specList(twice);
        for (String bad : List.of(line, second(line))) {
            assertThat(save(2, bad)).as(bad).isEqualTo("422 VALIDATION_FAILED");
            assertThat(all()).isEqualTo(before);
        }
    }

    @Test
    void theSameSpecNameOnDifferentLinesIsSaved() {
        String material = "{\"specName\":\"재질\",\"categorical\":\"%s\"}";
        assertThat(
                        save(
                                1,
                                specList(material.formatted("황동")),
                                second(specList(material.formatted("고무")))))
                .isEqualTo("200 2");
        assertThat(specs(1)).contains("황동");
        assertThat(specs(2)).contains("고무");
    }

    /** 이미 같은 이름이 둘 저장된 자료는 한쪽만 답해도 나머지를 지우지 않는다. */
    @Test
    void storedSpecsWithTheSameNameAreNotDropped() {
        save(1, BOLT);
        String stored =
                "{\"specList\":[{\"specName\":\"재질\",\"categorical\":\"황동\"},{\"specName\":\"재질\",\"categorical\":\"고무\"}]}";
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET specs = ?::jsonb WHERE purchase_request_id = ?")
                .params(stored, draft)
                .update();
        String before = all();
        assertThat(save(2, specList("{\"specName\":\"재질\",\"categorical\":\"청동\"}")))
                .isEqualTo("422 VALIDATION_FAILED");
        assertThat(all()).isEqualTo(before);
        assertThat(save(2, specList("{\"specName\":\"구경\",\"value\":30}"))).isEqualTo("200 3");
        assertThat(specs(1)).contains("황동", "고무", "구경");
    }

    @Test
    void sameSpecsWithExtraSpacesKeepTheReconfirmation() {
        save(1, BOLT);
        save(2, change("\"itemName\":\"너트\""));
        String specs = json.readTree(specs(1)).toString();
        String padded =
                specs.replace("\"specName\":\"", "\"specName\":\" ")
                        .replace("\"categorical\":\"", "\"categorical\":\" ");
        assertThat(padded).isNotEqualTo(specs);
        assertThat(save(3, change("\"specs\":" + padded))).isEqualTo("200 4");
        assertThat(reconfirm(1)).isEqualTo("{specs,requestedQty,requestedUom}");
    }

    @Test
    void savingAnExistingLineNeedsItsIdInTheHeader() {
        assertThat(send("1", 1, SEED_LINE, BOLT)).isEqualTo("404 NOT_FOUND");
        assertThat(send("1", 1, null, BOLT, VALVE)).isEqualTo("200 2");
        String before = all();
        String fixed = BOLT.replace("200.000", "5");
        assertThat(send("2", 2, null, fixed)).isEqualTo("422 VALIDATION_FAILED");
        assertThat(send("2", 2, lineId(2), fixed)).isEqualTo("404 NOT_FOUND");
        assertThat(all()).isEqualTo(before);
        assertThat(send("2", 2, lineId(1), fixed)).isEqualTo("200 3");
        // 여러 행을 함께 고칠 때는 그중 하나를 가리킨다
        assertThat(send("3", 3, lineId(2), fixed, VALVE)).isEqualTo("200 4");
    }

    @Test
    void rejectedSavesLeaveNothing() {
        save(1, BOLT, VALVE);
        String before = all();
        String fixed = BOLT.replace("200.000", "5");
        assertThat(save(1, fixed)).isEqualTo("409 VERSION_MISMATCH");
        assertThat(save("2", 1, fixed)).isEqualTo("409 VERSION_MISMATCH");
        assertThat(save("1", 2, fixed)).isEqualTo("409 VERSION_MISMATCH");
        // 앞 행이 맞아도 뒤의 행이 다른 구매요청의 것이면 함께 거절한다
        assertThat(
                        save(
                                2,
                                fixed,
                                VALVE.replace(
                                        "{\"lineNo\"",
                                        "{\"purchaseRequestLineId\":\""
                                                + SEED_LINE
                                                + "\",\"lineNo\"")))
                .isEqualTo("404 NOT_FOUND");
        for (String bad :
                List.of(
                        BOLT.replace("200.000", "0"),
                        BOLT.replace("200.000", "1.0001"),
                        BOLT.replace("2027-01-20", "2027-02-30"),
                        BOLT.replace("[]}", "[\"requestedQty\"]}"),
                        BOLT.replace("[]}", "[\"price\"]}"),
                        BOLT.replace(
                                "\"missing",
                                "\"termId\":\"" + UUID.randomUUID() + "\",\"missing"))) {
            assertThat(save(2, fixed.replace("\"lineNo\":1", "\"lineNo\":3"), bad))
                    .as(bad)
                    .isEqualTo("422 VALIDATION_FAILED");
        }
        assertThat(save(2, fixed, BOLT)).isEqualTo("422 VALIDATION_FAILED");
        assertThat(save(2)).isEqualTo("422 VALIDATION_FAILED");
        assertThat(all()).isEqualTo(before);
    }

    @Test
    void onlyOneOfTheSavesAtTheSameTimeIsKept() {
        save(1, BOLT);
        var saves =
                List.of("11", "22", "33", "44").stream()
                        .map(qty ->
                                CompletableFuture.supplyAsync(
                                        () -> save(2, BOLT.replace("200.000", qty))))
                        .toList();
        assertThat(saves.stream().map(CompletableFuture::join))
                .containsExactlyInAnyOrder(
                        "200 3",
                        "409 VERSION_MISMATCH",
                        "409 VERSION_MISMATCH",
                        "409 VERSION_MISMATCH");
        assertThat(request()).isEqualTo("ANSWER_WAIT 3");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "SUBMITTING",
                "RESULT_WAIT",
                "CORRECTION_WAIT",
                "REGISTERED",
                "CANCELLED",
                "DELETED"
            })
    void submittedOrEndedRequestIsNotChanged(String status) {
        save(1, BOLT);
        jdbc.sql("UPDATE venfit.purchase_request SET status = ? WHERE purchase_request_id = ?")
                .params(status, draft)
                .update();
        String before = all();
        assertThat(save(2, BOLT.replace("200.000", "5"))).isEqualTo("409 DRAFT_NOT_EDITABLE");
        assertThat(all()).isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource({"REJECTED, 200 3", "NOT_PROCESSED, 200 3", "UNKNOWN, 409 DRAFT_NOT_EDITABLE"})
    void refusedSubmissionCanBeCorrected(String result, String answer) {
        save(1, BOLT);
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET status = 'CORRECTION_WAIT', request_key = 'k1', wait_kind = 'HUMAN_REVIEW' WHERE purchase_request_id = ?")
                .param(draft)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.execution (tenant_id, action, target_type, target_id, request_key, payload_hash, actor, started_at, status)
                        SELECT tenant_id, 'ERP_PR_CREATE', 'PURCHASE_REQUEST', purchase_request_id, 'k1', 'h', 'M20101', now(), ?
                        FROM venfit.purchase_request WHERE purchase_request_id = ?\
                        """)
                .params(result, draft)
                .update();
        assertThat(save(2, BOLT)).isEqualTo(answer);
    }

    private void confirm() {
        jdbc.sql(
                        """
                        UPDATE venfit.purchase_request_line SET erp_item_code = 'M8-1', item_lookup_ref = '{}', erp_qty = 200, erp_uom = 'EA',
                            conversion_evidence = '{}', missing_fields = '{}', line_status = 'READY' WHERE purchase_request_id = ?\
                        """)
                .param(draft)
                .update();
    }

    private String save(int version, String... lines) {
        return save(Integer.toString(version), version, lines);
    }

    /** 이미 있는 행을 고치면 그 행의 ID를 헤더에 넣는다. */
    private String save(String ifMatch, int version, String... lines) {
        String lineId =
                Stream.of(lines)
                        .map(line -> lineId(json.readTree(line).path("lineNo").asInt()))
                        .filter(Objects::nonNull)
                        .findFirst()
                        .orElse(null);
        return send(ifMatch, version, lineId, lines);
    }

    private String lineId(int number) {
        return jdbc.sql(
                        "SELECT purchase_request_line_id::text FROM venfit.purchase_request_line WHERE purchase_request_id = ? AND line_no = ?")
                .params(draft, number)
                .query(String.class)
                .optional()
                .orElse(null);
    }

    /** 상태 코드와, 저장했으면 새 버전 아니면 오류 코드. */
    private String send(String ifMatch, int version, String lineId, String... lines) {
        try {
            var headers = new HttpHeaders();
            if (lineId != null) {
                headers.add("X-Pr-Line-Id", lineId);
            }
            var response =
                    mvc.perform(
                                    put("/tools/v1/purchase-requests/" + draft + "/draft")
                                            .requestAttr(
                                                    ToolRun.NAME,
                                                    new ToolRun(run, "CHAT", "M20101"))
                                            .headers(headers)
                                            .header("X-Pr-Id", draft)
                                            .header("If-Match", ifMatch)
                                            .contentType("application/json")
                                            .content(
                                                    "{\"versionNo\":"
                                                            + version
                                                            + ",\"lines\":["
                                                            + String.join(",", lines)
                                                            + "]}"))
                            .andReturn()
                            .getResponse();
            var body = json.readTree(response.getContentAsString());
            return response.getStatus()
                    + " "
                    + (response.getStatus() == 200
                            ? body.path("data").path("versionNo").asString()
                            : body.path("error").path("code").asString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** U-017. 상태 코드와 오류 코드. */
    private String submit(int version) {
        try {
            var response = submitted(version);
            return response.getStatus()
                    + " "
                    + json.readTree(response.getContentAsString())
                            .path("error")
                            .path("code")
                            .asString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private MockHttpServletResponse submitted(int version) throws Exception {
        CurrentUser before = TempCommon.user;
        TempCommon.user = new CurrentUser("M20101", Set.of(CurrentUser.Role.REQUESTER));
        try {
            return mvc.perform(
                            post("/api/v1/purchase-requests/" + draft + "/submit")
                                    .header(
                                            "Idempotency-Key",
                                            UUID.randomUUID().toString().replace("-", ""))
                                    .contentType("application/json")
                                    .content("{\"confirmedVersionNo\":" + version + "}"))
                    .andReturn()
                    .getResponse();
        } finally {
            TempCommon.user = before;
        }
    }

    private String request() {
        return jdbc.sql(
                        "SELECT status || ' ' || version FROM venfit.purchase_request WHERE purchase_request_id = ?")
                .param(draft)
                .query(String.class)
                .single();
    }

    private String line(int number) {
        return jdbc.sql(
                        """
                        SELECT concat_ws('|', raw_text, COALESCE(item_name, '-'), COALESCE(requested_qty::text, '-'), COALESCE(requested_uom, '-'),
                            COALESCE(requested_delivery_date::text, '-'), missing_fields::text, line_status, COALESCE(erp_item_code, '-'), COALESCE(erp_qty::text, '-'))
                        FROM venfit.purchase_request_line WHERE purchase_request_id = ? AND line_no = ?\
                        """)
                .params(draft, number)
                .query(String.class)
                .single();
    }

    private static String change(String fields) {
        return "{\"lineNo\":1,\"rawText\":\"x\",\"missingFields\":[]," + fields + "}";
    }

    private static String second(String line) {
        return line.replace("\"lineNo\":1", "\"lineNo\":2");
    }

    private static String specList(String spec) {
        return change("\"specs\":{\"specList\":[" + spec + "]}");
    }

    private void resumePoint(String value) {
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET resume_point = ?::jsonb WHERE purchase_request_id = ?")
                .params(value, draft)
                .update();
    }

    private String resumePoint() {
        return jdbc.sql(
                        "SELECT resume_point::text AS point FROM venfit.purchase_request WHERE purchase_request_id = ?")
                .param(draft)
                .query((rs, n) -> new String[] {rs.getString("point")})
                .single()[0];
    }

    private String unconfirmed(int number) {
        return jdbc.sql(
                        "SELECT (resume_point -> 'unconfirmedSpecs' -> ?)::text AS parts FROM venfit.purchase_request WHERE purchase_request_id = ?")
                .params(lineId(number), draft)
                .query((rs, n) -> new String[] {rs.getString("parts")})
                .single()[0];
    }

    private String reconfirm(int number) {
        return jdbc.sql(
                        "SELECT reconfirm_fields::text FROM venfit.purchase_request_line WHERE purchase_request_id = ? AND line_no = ?")
                .params(draft, number)
                .query(String.class)
                .single();
    }

    private String specs(int number) {
        return jdbc.sql(
                        "SELECT specs::text FROM venfit.purchase_request_line WHERE purchase_request_id = ? AND line_no = ?")
                .params(draft, number)
                .query(String.class)
                .single();
    }

    private String row(int number) {
        return jdbc.sql(
                        "SELECT l::text FROM venfit.purchase_request_line l WHERE purchase_request_id = ? AND line_no = ?")
                .params(draft, number)
                .query(String.class)
                .single();
    }

    private int count(String condition) {
        return jdbc.sql(
                        "SELECT count(*) FROM venfit.purchase_request_line WHERE purchase_request_id = ? AND "
                                + condition)
                .param(draft)
                .query(Integer.class)
                .single();
    }

    private String all() {
        return jdbc.sql(
                        """
                        SELECT (SELECT string_agg(p::text, ';' ORDER BY p.purchase_request_id) FROM venfit.purchase_request p)
                            || (SELECT string_agg(l::text, ';' ORDER BY l.purchase_request_line_id) FROM venfit.purchase_request_line l)\
                        """)
                .query(String.class)
                .single();
    }
}
