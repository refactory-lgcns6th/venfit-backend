package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class RfqTargetsTests {

    static final UUID LINE = UUID.fromString("10000000-0000-4000-8000-000000000011");
    static final UUID CANDIDATE = UUID.fromString("10000000-0000-4000-8000-000000000031");

    @Autowired RfqTargets targets;
    @Autowired JdbcClient jdbc;
    @Autowired Access access;

    @Test
    void buyerSeesRequestAndThreeSelectedVendors() {
        String buyer = access.currentUser().empNo();
        assertThat(
                        jdbc.sql(
                                        "SELECT erp_pr_no FROM venfit.purchase_request WHERE buyer_emp_no = ?")
                                .param(buyer)
                                .query(String.class)
                                .list())
                .containsExactly("0010001046");
        Stream.of(1014L, 1001L, 1016L).forEach(v -> targets.select(LINE, v, null, buyer));
        assertThat(targets.selected(LINE))
                .extracting(RfqTargets.RfqTarget::vendorId)
                .containsExactly(1014L, 1001L, 1016L);
    }

    @Test
    void selectRemoveSelectKeepsOneRow() {
        var first = targets.select(LINE, 1014, CANDIDATE, "P20101");
        targets.remove(LINE, 1014, "P20101");
        assertThat(targets.selected(LINE)).isEmpty();
        assertThat(targets.select(LINE, 1014, CANDIDATE, "P20101")).isEqualTo(first);
        assertThat(targets.selected(LINE)).containsExactly(first);
        assertThat(count("rfq_vendor")).isEqualTo(1);
    }

    @Test
    void selectSavesDefaultDeadline() {
        targets.select(LINE, 1014, CANDIDATE, "P20101");
        String week =
                " WHERE reply_deadline BETWEEN now() + interval '7 days' - interval '5 minutes' AND now() + interval '7 days' + interval '5 minutes'";
        assertThat(count("rfq" + week)).isEqualTo(1);
        assertThat(count("rfq_vendor" + week)).isEqualTo(1);
    }

    @Test
    void concurrentFirstSelectionsMakeOneRfq() {
        Stream.of(1014L, 1001L, 1016L, 1014L)
                .map(v -> CompletableFuture.runAsync(() -> targets.select(LINE, v, null, "P20101")))
                .toList()
                .forEach(CompletableFuture::join);
        assertThat(count("rfq")).isEqualTo(1);
        assertThat(targets.selected(LINE))
                .extracting(RfqTargets.RfqTarget::vendorId)
                .containsExactlyInAnyOrder(1014L, 1001L, 1016L);
    }

    @Test
    void sentVendorCannotChange() {
        targets.select(LINE, 1014, CANDIDATE, "P20101");
        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'REPLY_WAIT'").update();
        assertThatThrownBy(() -> targets.remove(LINE, 1014, "P20101"))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.RFQ_ALREADY_SENT));
    }

    private int count(String table) {
        return jdbc.sql("SELECT count(*) FROM venfit." + table).query(Integer.class).single();
    }
}
