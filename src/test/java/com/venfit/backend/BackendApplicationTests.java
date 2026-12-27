package com.venfit.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.temp.TempCommon;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TempCommon.class) // 로그인 등 공통 코드가 오면 지운다
class BackendApplicationTests {

    @Autowired EntityManager entityManager;

    @Autowired JdbcClient jdbcClient;

    @Autowired MockMvc mockMvc;

    @Test
    void jpaAndJdbcClientQueryTheSamePostgres() {
        // 서버 시작 시각까지 같아야 같은 서버의 같은 DB다
        String sql =
                "SELECT current_database() || ' ' || pg_postmaster_start_time() || ' ' || current_setting('server_version')";
        Object jpa = entityManager.createNativeQuery(sql).getSingleResult();
        assertThat(jpa).asString().startsWith("venfit_test ").contains(" 16.16");
        assertThat(jdbcClient.sql(sql).query(String.class).single()).isEqualTo(jpa);
    }

    @Test
    void flywayAppliesMigrations() {
        assertThat(
                        jdbcClient
                                .sql("SELECT count(*) FROM pg_extension WHERE extname = 'vector'")
                                .query(Integer.class)
                                .single())
                .isOne();
        assertThat(
                        jdbcClient
                                .sql(
                                        "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success")
                                .query(Integer.class)
                                .single())
                .isOne();
    }

    @Test
    void healthEndpointsRespond() throws Exception {
        mockMvc.perform(get("/healthz")).andExpect(status().isOk());
        mockMvc.perform(get("/readyz")).andExpect(status().isOk());
    }
}
