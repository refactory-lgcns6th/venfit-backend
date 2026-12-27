package com.venfit.backend.mirror;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.temp.TempCommon;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@IntegrationTest
class MirrorSyncRequestTests {

    private static final String URL = "/api/v1/admin/mirror/syncs";
    private static final String KEY = UUID.randomUUID().toString();

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;

    private CurrentUser previous;

    @BeforeEach
    void login() {
        previous = TempCommon.user;
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.OPERATOR));
    }

    @AfterEach
    void restore() {
        TempCommon.user = previous;
    }

    private MockHttpServletRequestBuilder request(String key) {
        return post(URL)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}");
    }

    @Test
    void unprefixedRequestIsNotExposed() throws Exception {
        mvc.perform(
                        post("/admin/mirror/syncs")
                                .header("Idempotency-Key", KEY)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void keepsOriginalUuidAndMatchesEquivalentHeaders() throws Exception {
        mvc.perform(request(" " + KEY.toUpperCase() + " ")).andExpect(status().isAccepted());
        String id =
                jdbc.sql(
                                "SELECT task_run_id FROM venfit.task_run WHERE task = 'MIRROR_SYNC' AND event_id = ?")
                        .param(KEY.toUpperCase())
                        .query(UUID.class)
                        .single()
                        .toString();
        mvc.perform(request(KEY.replace("-", "")))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.taskRunId").value(id));
    }

    @Test
    void sameRequestKeepsItsIdEvenAfterCompletionAndDuringAnotherRun() throws Exception {
        mvc.perform(request(KEY)).andExpect(status().isAccepted());
        String id =
                jdbc.sql(
                                """
                                SELECT task_run_id FROM venfit.task_run WHERE task = 'MIRROR_SYNC' AND event_id = ?
                                AND start_kind = 'USER_ACTION' AND actor = 'P20101' AND status = 'PENDING' AND attempt_count = 0
                                """)
                        .param(KEY)
                        .query(UUID.class)
                        .single()
                        .toString();
        mvc.perform(get(URL).param("status", "PENDING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].taskRunId").value(id))
                .andExpect(jsonPath("$.data[0].status").value("PENDING"));
        String next = UUID.randomUUID().toString();
        for (String state : new String[] {"PENDING", "RUNNING"}) {
            jdbc.sql("UPDATE venfit.task_run SET status = ? WHERE event_id = ?")
                    .params(state, KEY)
                    .update();
            mvc.perform(request(KEY))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.data.taskRunId").value(id));
            mvc.perform(request(next))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("SYNC_IN_PROGRESS"));
        }
        jdbc.sql("UPDATE venfit.task_run SET status = 'DONE' WHERE event_id = ?")
                .param(KEY)
                .update();
        mvc.perform(request(next)).andExpect(status().isAccepted());
        mvc.perform(request(KEY.replace("-", "")))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.taskRunId").value(id));
        assertThat(
                        jdbc.sql("SELECT count(*) FROM venfit.task_run WHERE task = 'MIRROR_SYNC'")
                                .query(Integer.class)
                                .single())
                .isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void concurrentRequestsCreateOnlyOneRow(boolean sameKey) throws Exception {
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Integer> send =
                    () -> {
                        gate.await();
                        return mvc.perform(request(sameKey ? KEY : UUID.randomUUID().toString()))
                                .andReturn()
                                .getResponse()
                                .getStatus();
                    };
            var first = pool.submit(send);
            var second = pool.submit(send);
            assertThat(List.of(first.get(), second.get()))
                    .containsExactlyInAnyOrder(202, sameKey ? 202 : 409);
        }
        assertThat(
                        jdbc.sql("SELECT count(*) FROM venfit.task_run WHERE task = 'MIRROR_SYNC'")
                                .query(Integer.class)
                                .single())
                .isOne();
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    void onlyOperatorsAndAdminsMayEnqueue(Role role) throws Exception {
        TempCommon.user = new CurrentUser("P20101", Set.of(role));
        mvc.perform(request(KEY))
                .andExpect(
                        role == Role.ADMIN || role == Role.OPERATOR
                                ? status().isAccepted()
                                : status().isForbidden());
    }

    @Test
    void rejectsInvalidRequestsBeforeEnqueuing() throws Exception {
        mvc.perform(post(URL)).andExpect(status().is(422));
        mvc.perform(request(KEY).content("")).andExpect(status().is(422));
        mvc.perform(request(KEY).content("null")).andExpect(status().is(422));
        mvc.perform(request("bad")).andExpect(status().is(422));
        mvc.perform(request(KEY).content("{\"tenantId\":\"other\"}")).andExpect(status().is(422));
        TempCommon.user = null;
        mvc.perform(request(KEY)).andExpect(status().isUnauthorized());
        assertThat(
                        jdbc.sql("SELECT count(*) FROM venfit.task_run WHERE task = 'MIRROR_SYNC'")
                                .query(Integer.class)
                                .single())
                .isZero();
    }
}
