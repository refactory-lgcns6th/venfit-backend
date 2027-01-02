package com.venfit.backend.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.rfq.RfqApiTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/** U-014 품목 확정과 수량 환산. 환산 계산 자체는 UnitConversionTests가 본다. */
class ItemSelectionTests extends RfqApiTest {

    private static final String PR =
            "/api/v1/purchase-requests/10000000-0000-4000-8000-000000000001";
    private static final String SECOND = "10000000-0000-4000-8000-000000000012";
    private static final String NONE = "{'result':'NONE','items':[]}";
    private static final String PACK =
            "'orderUnit':'M','packageRule':{'unit':'ROLL','qty':'50.000'}";
    private static final String ROLL = item("A", PACK);

    /** 첫 행은 3롤을 요청했고 품목코드만 비어 있다. 둘째 행은 준비가 끝났다. */
    @BeforeEach
    void lineWithoutItemCode() {
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET status = 'ANSWER_WAIT', request_key = NULL, erp_pr_no = NULL, registered_at = NULL, buyer_emp_no = NULL")
                .update();
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET line_status = 'READY', erp_line_ref = NULL, recommended_at = NULL, missing_fields = '{}'")
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line (purchase_request_line_id, tenant_id, purchase_request_id, line_no, raw_text, item_name, specs,
                            erp_item_code, requested_qty, requested_uom, erp_qty, erp_uom, requested_delivery_date, line_status, missing_fields)
                        SELECT ?::uuid, tenant_id, purchase_request_id, 2, raw_text, item_name, specs, erp_item_code, requested_qty, requested_uom, erp_qty, erp_uom,
                            requested_delivery_date, line_status, missing_fields FROM venfit.purchase_request_line\
                        """)
                .param(SECOND)
                .update();
        jdbc.sql(
                        """
                        UPDATE venfit.purchase_request_line SET erp_item_code = NULL, erp_qty = NULL, erp_uom = NULL, requested_qty = 3, requested_uom = 'ROLL',
                            line_status = 'ITEM_LOOKUP_WAIT', missing_fields = '{erpItemCode}' WHERE line_no = 1\
                        """)
                .update();
        login("M20101", Role.REQUESTER);
        ADAPTER.items = ROLL;
    }

    @Test
    void savesTheConvertedQuantityWithItsEvidence() {
        String other = row(SECOND);
        var reply = select("1", "{'itemCode':'A'}");
        assertThat(reply.status()).as(reply.toString()).isEqualTo(200);
        assertThat(reply.data().propertyNames()).containsExactlyInAnyOrder("versionNo", "line");
        assertThat(reply.data().path("versionNo").asInt()).isEqualTo(2);
        assertThat(reply.data().path("line"))
                .isEqualTo(
                        tree(
                                "{'erpItemCode':'A','lineStatus':'READY','erpQty':'150.000','erpUom':'M','conversionEvidence':"
                                        + "{'kind':'ERP_PACK','itemCode':'A','fromUnit':'ROLL','toUnit':'M','conversionFactor':'50.000'}}"));
        assertThat(ADAPTER.itemQuery).isEqualTo("code=A");
        assertThat(ADAPTER.calls.getLast().token()).isEqualTo("token-M20101");

        var saved = savedDraft();
        assertThat(saved.path("status").asString()).isEqualTo("CONFIRM_WAIT");
        JsonNode line = saved.path("lines").get(0);
        assertThat(line.path("requestedQty").asString()).isEqualTo("3.000");
        assertThat(line.path("requestedUom").asString()).isEqualTo("ROLL");
        assertThat(line.path("erpQty").asString()).isEqualTo("150.000");
        assertThat(line.path("conversionEvidence"))
                .isEqualTo(reply.data().path("line").path("conversionEvidence"));
        assertThat(line.path("missingFields")).hasToString("[]");
        assertThat(
                        value(
                                "SELECT (item_lookup_ref -> 'item' -> 'packageRule' ->> 'qty') || jsonb_exists(item_lookup_ref, 'lookedUpAt') FROM venfit.purchase_request_line WHERE line_no = 1"))
                .isEqualTo("50.000true");
        assertThat(row(SECOND)).isEqualTo(other);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "2.000 | 박스 | EA  | ,'packageRule':{'unit':'BOX','qty':'10.000'} | 20.000",
                "2.000 | 박스 | EA  | ,'packageRule':{'unit':'BX','qty':'10.000'}  | 20.000",
                "30.000| 개   | EA  |                                             | 30.000",
                "2.000 | BOX  | BX  |                                             | 2.000",
                "2.000 | 롤   | RL  |                                             | 2.000",
                "2.000 | 세트 | SET |                                             | 2.000"
            })
    void savesErpQuantitiesWithoutReplacingTheRequestedUnits(
            String qty, String unit, String orderUnit, String pack, String erpQty) {
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET requested_qty = ?::numeric, requested_uom = ? WHERE line_no = 1")
                .params(qty, unit)
                .update();
        ADAPTER.items = item("A", "'orderUnit':'" + orderUnit + "'" + (pack == null ? "" : pack));

        var reply = select("1", "{'itemCode':'A'}");
        assertThat(reply.status()).as(reply.toString()).isEqualTo(200);
        var line = savedDraft().path("lines").get(0);
        assertThat(line.path("lineStatus").asString()).isEqualTo("READY");
        assertThat(line.path("requestedQty").asString()).isEqualTo(qty);
        assertThat(line.path("requestedUom").asString()).isEqualTo(unit);
        assertThat(line.path("erpQty").asString()).isEqualTo(erpQty);
        assertThat(line.path("erpUom").asString()).isEqualTo(orderUnit);
        var evidence = line.path("conversionEvidence");
        assertThat(evidence.path("fromUnit").asString()).isEqualTo(unit);
        assertThat(evidence.path("toUnit").asString()).isEqualTo(orderUnit);
        assertThat(reply.data().path("line").path("conversionEvidence")).isEqualTo(evidence);
    }

    /** 보류여도 코드는 남고, 반올림한 수량은 저장하지 않는다. */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            quoteCharacter = '~',
            value = {
                "2   | 박스 | 'orderUnit':'EA'                                                                         | CONVERSION_UNKNOWN",
                "2   | 묶음 | 'orderUnit':'EA','packageRule':{'unit':'BOX','qty':'10.000'}                            | CONVERSION_UNKNOWN",
                "3   | ROLL | 'orderUnit':'M'                                                                          | CONVERSION_UNKNOWN",
                "3   | ROLL | 'packageRule':{'unit':'ROLL','qty':'50.000'}                                             | UNIT_UNKNOWN",
                "0.5 | M    | 'orderUnit':'M'                                                                          | PRECISION_UNKNOWN",
                "0.5 | ROLL | 'orderUnit':'M','orderUnitDecimals':0,'packageRule':{'unit':'ROLL','qty':'25.000'}       | INEXACT_CONVERSION"
            })
    void holdsWithoutRoundingAndRefusesSubmission(
            String qty, String unit, String erp, String reason) {
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET requested_qty = ?::numeric, requested_uom = ? WHERE line_no = 1")
                .params(qty, unit)
                .update();
        ADAPTER.items = item("A", erp);
        var reply = select("1", "{'itemCode':'A'}");
        assertThat(reply.data().path("line"))
                .isEqualTo(
                        tree(
                                "{'erpItemCode':'A','lineStatus':'QTY_HOLD','holdReason':'"
                                        + reason
                                        + "'}"));
        var line = savedDraft().path("lines").get(0);
        assertThat(line.path("holdReason").asString()).isEqualTo(reason);
        assertThat(line.path("erpItemCode").asString()).isEqualTo("A");
        assertThat(line.path("erpQty").isNull()).isTrue();
        refusesSubmission();
    }

    /** 다시 고르면 이전 품목의 환산값, 근거, 보류 사유가 남지 않는다. */
    @Test
    void selectingAgainLeavesNothingOfThePreviousItem() {
        assertThat(answer(select("1", "{'itemCode':'A'}"))).isEqualTo("200 2");
        ADAPTER.items = item("B", "'orderUnit':'EA'");
        assertThat(select("2", "{'itemCode':'B'}").data().path("line"))
                .isEqualTo(
                        tree(
                                "{'erpItemCode':'B','lineStatus':'QTY_HOLD','holdReason':'CONVERSION_UNKNOWN'}"));
        var held = savedDraft().path("lines").get(0);
        for (String gone : List.of("erpQty", "erpUom", "conversionEvidence")) {
            assertThat(held.path(gone).isNull()).as(gone).isTrue();
        }

        var manual =
                select(
                        "3",
                        "{'itemCode':'B','manualConversion':{'quantityPerUnit':'100.000','unit':'개'}}");
        assertThat(manual.data().path("line"))
                .isEqualTo(
                        tree(
                                "{'erpItemCode':'B','lineStatus':'READY','erpQty':'300.000','erpUom':'EA','conversionEvidence':"
                                        + "{'kind':'REQUESTER_ANSWER','itemCode':'B','fromUnit':'ROLL','toUnit':'EA','conversionFactor':'100.000'}}"));
        assertThat(value("SELECT hold_reason FROM venfit.purchase_request_line WHERE line_no = 1"))
                .isEqualTo("null");

        ADAPTER.items = NONE;
        assertThat(answer(select("4", "{'unregistered':true}"))).isEqualTo("200 5");
        assertThat(
                        value(
                                """
                                SELECT concat(erp_item_code, erp_qty, erp_uom, conversion_evidence, hold_reason, item_lookup_ref)
                                FROM venfit.purchase_request_line WHERE line_no = 1\
                                """))
                .isEmpty();
    }

    @Test
    void unregisteredItemWaitsUntilItIsFoundInTheErp() {
        ADAPTER.items = NONE;
        var reply = select("1", "{'unregistered':true}");
        assertThat(reply.data().path("line"))
                .isEqualTo(tree("{'erpItemCode':null,'lineStatus':'ITEM_UNREGISTERED'}"));
        assertThat(ADAPTER.itemQuery).isEqualTo("name=글라스 리프트 핀");
        assertThat(savedDraft().path("status").asString()).isEqualTo("ANSWER_WAIT");
        assertThat(savedDraft().path("lines").get(0).path("missingFields"))
                .hasToString("[\"erpItemCode\"]");
        refusesSubmission();

        ADAPTER.items = ROLL;
        assertThat(answer(select("2", "{'itemCode':'A'}"))).isEqualTo("200 3");
        assertThat(savedDraft().path("status").asString()).isEqualTo("CONFIRM_WAIT");
    }

    /** 후보를 확인하고 해당 품목이 없다고 고르면 후보가 있어도 미등록이다. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{'result':'NONE','items':[]}",
                "{'result':'SINGLE','items':[{'itemCode':'A'}]}",
                "{'result':'MULTIPLE','items':[{'itemCode':'A'},{'itemCode':'B'}]}"
            })
    void checkedCandidatesStayUnregistered(String erp) {
        ADAPTER.items = erp;
        var reply = select("1", "{'unregistered':true,'candidatesChecked':true}");
        assertThat(reply.data().path("line"))
                .isEqualTo(tree("{'erpItemCode':null,'lineStatus':'ITEM_UNREGISTERED'}"));
        assertThat(ADAPTER.itemQuery).isEqualTo("name=글라스 리프트 핀");
        refusesSubmission();
    }

    @Test
    void uncheckedCandidatesAreRefused() {
        String before = all();
        assertThat(answer(select("1", "{'unregistered':true,'candidatesChecked':false}")))
                .isEqualTo("422 ITEM_AMBIGUOUS");
        assertThat(all()).isEqualTo(before);
        ADAPTER.items = NONE;
        assertThat(answer(select("1", "{'unregistered':true,'candidatesChecked':false}")))
                .isEqualTo("200 2");
    }

    /** 수량을 바꿔 코드 재확인이 남은 행은 다시 고르면 풀리고, 다른 재확인 항목은 남는다. */
    @Test
    void clearsOnlyTheItemCodeFromTheFieldsToReconfirm() {
        assertThat(answer(select("1", "{'itemCode':'A'}"))).isEqualTo("200 2");
        assertThat(
                        call(patch(PR + "/lines/" + LINE)
                                        .header("If-Match", "2")
                                        .contentType("application/json")
                                        .content("{\"requestedQty\":4}"))
                                .status())
                .isEqualTo(200);
        assertThat(savedDraft().path("lines").get(0).path("needsReconfirm"))
                .hasToString("[\"erpItemCode\"]");
        var line = select("3", "{'itemCode':'A'}").data().path("line");
        assertThat(line.path("erpQty").asString()).isEqualTo("200.000");
        assertThat(line.path("lineStatus").asString()).isEqualTo("READY");

        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET reconfirm_fields = '{specs,erpItemCode}' WHERE line_no = 1")
                .update();
        assertThat(
                        select("4", "{'itemCode':'A'}")
                                .data()
                                .path("line")
                                .path("lineStatus")
                                .asString())
                .isEqualTo("NEEDS_ANSWER");
        assertThat(savedDraft().path("lines").get(0).path("needsReconfirm"))
                .hasToString("[\"specs\"]");
        assertThat(savedDraft().path("status").asString()).isEqualTo("ANSWER_WAIT");
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            quoteCharacter = '~',
            value = {
                "503 ERP_UNAVAILABLE | 503 ERP_UNAVAILABLE | 503 ERP_UNAVAILABLE",
                "403 ERP_FORBIDDEN | 403 ERP_FORBIDDEN | 403 ERP_FORBIDDEN",
                "404 NOT_FOUND | 503 ERP_UNAVAILABLE | 503 ERP_UNAVAILABLE",
                "{'result':'NONE'} | 503 ERP_UNAVAILABLE | 503 ERP_UNAVAILABLE",
                "{'result':'SINGLE','items':[]} | 503 ERP_UNAVAILABLE | 503 ERP_UNAVAILABLE",
                "{'result':'SINGLE','items':[{'itemCode':'B','orderUnit':'M'}]} | 503 ERP_UNAVAILABLE | 422 ITEM_AMBIGUOUS",
                "{'result':'MULTIPLE','items':[{'itemCode':'A'},{'itemCode':'A'}]} | 422 ITEM_AMBIGUOUS | 422 ITEM_AMBIGUOUS",
                "{'result':'NONE','items':[]} | 422 ITEM_NOT_FOUND | "
            })
    void failedLookupOrChoiceKeepsTheDraft(String erp, String selected, String unregistered) {
        String before = all();
        ADAPTER.items = erp.replace('\'', '"');
        assertThat(answer(select("1", "{'itemCode':'A'}"))).isEqualTo(selected);
        if (unregistered != null) {
            assertThat(answer(select("1", "{'unregistered':true}"))).isEqualTo(unregistered);
            // 후보를 확인했어도 조회에 실패하면 저장하지 않는다
            if (!unregistered.endsWith("ITEM_AMBIGUOUS")) {
                assertThat(answer(select("1", "{'unregistered':true,'candidatesChecked':true}")))
                        .isEqualTo(unregistered);
            }
        }
        assertThat(all()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{'itemCode':null}",
                "{'itemCode':' '}",
                "{'itemCode':1}",
                "{'unregistered':false}",
                "{'unregistered':'true'}",
                "{'itemCode':'A','unregistered':true}",
                "{'itemCode':'A','candidatesChecked':true}",
                "{'itemCode':'A','candidatesChecked':false}",
                "{'itemCode':'A','candidatesChecked':null}",
                "{'candidatesChecked':true}",
                "{'unregistered':false,'candidatesChecked':true}",
                "{'unregistered':true,'candidatesChecked':'true'}",
                "{'unregistered':true,'candidatesChecked':1}",
                "{'unregistered':true,'candidatesChecked':null}",
                "{'itemCode':'A','unregistered':true,'candidatesChecked':true}",
                "{'itemCode':'A','manualConversion':{'quantityPerUnit':'50.000','unit':'M'}}"
            })
    void wrongInputChangesNothing(String body) {
        String before = all();
        assertThat(answer(select("1", body))).isEqualTo("422 VALIDATION_FAILED");
        assertThat(all()).isEqualTo(before);
    }

    @Test
    void unregisteredNeedsAnItemName() {
        jdbc.sql("UPDATE venfit.purchase_request_line SET item_name = NULL WHERE line_no = 1")
                .update();
        var reply = select("1", "{'unregistered':true}");
        assertThat(answer(reply)).isEqualTo("422 VALIDATION_FAILED");
        assertThat(reply.body().path("error").path("details").toString())
                .isEqualTo("[{\"field\":\"itemName\",\"lineId\":\"" + LINE + "\"}]");
        assertThat(ADAPTER.calls).isEmpty();
    }

    /** ERP를 부르는 동안 다른 수정이 끝날 수 있고, 그러면 옛 수량으로 환산한 값을 저장하지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"{'itemCode':'A'}", "{'unregistered':true}"})
    void changeDuringTheLookupIsNotBlockedAndWins(String body) {
        var during = new AtomicReference<String>();
        ADAPTER.items = body.contains("unregistered") ? NONE : ROLL;
        ADAPTER.duringItems =
                () ->
                        during.set(
                                CompletableFuture.supplyAsync(() ->
                                                answer(
                                                        call(
                                                                patch(PR + "/lines/" + LINE)
                                                                        .header("If-Match", "1")
                                                                        .contentType(
                                                                                "application/json")
                                                                        .content(
                                                                                "{\"requestedQty\":7}"))))
                                        .orTimeout(5, TimeUnit.SECONDS)
                                        .join());
        assertThat(answer(select("1", body))).isEqualTo("409 VERSION_MISMATCH");
        assertThat(during.get()).isEqualTo("200 2");
        var line = savedDraft().path("lines").get(0);
        assertThat(line.path("requestedQty").asString()).isEqualTo("7.000");
        assertThat(line.path("erpItemCode").isNull()).isTrue();
        assertThat(line.path("lineStatus").asString()).isEqualTo("ITEM_LOOKUP_WAIT");
    }

    /** 거절할 요청은 ERP를 부르기 전에 거절한다. */
    @Test
    void refusesOthersAndOldVersionsBeforeAskingTheErp() {
        String before = all();
        String body = "{'itemCode':'A'}";
        assertThat(answer(select("0", body))).isEqualTo("409 VERSION_MISMATCH");
        assertThat(answer(select(PR, UUID.randomUUID().toString(), "1", body)))
                .isEqualTo("404 NOT_FOUND");
        login("M20101", Role.BUYER);
        assertThat(answer(select("1", body))).isEqualTo("403 FORBIDDEN");
        login("M20102", Role.REQUESTER);
        assertThat(answer(select("1", body))).isEqualTo("404 NOT_FOUND");
        login("M20101", Role.REQUESTER);
        assertThat(all()).isEqualTo(before);

        jdbc.sql("UPDATE venfit.purchase_request SET status = 'SUBMITTING'").update();
        assertThat(answer(select("1", body))).isEqualTo("409 DRAFT_NOT_EDITABLE");
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET status = 'ANSWER_WAIT', tenant_id = gen_random_uuid()")
                .update();
        assertThat(answer(select("1", body))).isEqualTo("404 NOT_FOUND");
        assertThat(ADAPTER.calls).isEmpty();
    }

    private void refusesSubmission() {
        assertThat(write(PR + "/submit", key(), Map.of("confirmedVersionNo", 2)).code())
                .isEqualTo("MISSING_REQUIRED");
        assertThat(ADAPTER.count("POST", "")).isZero();
    }

    private static String item(String code, String rest) {
        return "{'result':'SINGLE','items':[{'itemCode':'" + code + "'," + rest + "}]}";
    }

    private JsonNode savedDraft() {
        return read(PR + "/draft").data();
    }

    private JsonNode tree(String text) {
        return json.readTree(text.replace('\'', '"'));
    }

    private Reply select(String ifMatch, String body) {
        return select(PR, LINE, ifMatch, body);
    }

    private Reply select(String request, String line, String ifMatch, String body) {
        if (ADAPTER.items != null) {
            ADAPTER.items = ADAPTER.items.replace('\'', '"');
        }
        return call(
                post(request + "/lines/" + line + "/item-selection")
                        .header("If-Match", ifMatch)
                        .contentType("application/json")
                        .content(body.replace('\'', '"')));
    }

    private static String answer(Reply reply) {
        return reply.status()
                + " "
                + (reply.status() == 200
                        ? reply.data().path("versionNo").asString()
                        : reply.code());
    }

    private String row(String line) {
        return value(
                "SELECT l::text FROM venfit.purchase_request_line l WHERE purchase_request_line_id = '"
                        + line
                        + "'");
    }

    private String all() {
        return value(
                """
                SELECT (SELECT string_agg(p::text, ';' ORDER BY p.purchase_request_id) FROM venfit.purchase_request p)
                    || (SELECT string_agg(l::text, ';' ORDER BY l.purchase_request_line_id) FROM venfit.purchase_request_line l)\
                """);
    }
}
