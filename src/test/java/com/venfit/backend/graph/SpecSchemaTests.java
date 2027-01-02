package com.venfit.backend.graph;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

/** T-32 스펙 스키마 조회 시험. */
@IntegrationTest
class SpecSchemaTests {

    private static final UUID LINE = UUID.fromString("10000000-0000-4000-8000-000000000011");

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired SpecSchemas schemas;

    @BeforeEach
    @AfterEach
    void cleanSpecSchemas() {
        jdbc.sql(
                        "DELETE FROM common_mirror.graph_spec_schema WHERE graph_schema_version_id IN (90001, 90002, 90003, 90010)")
                .update();
        jdbc.sql(
                        "DELETE FROM common_mirror.graph_schema_version WHERE graph_schema_version_id IN (90001, 90002, 90003, 90010)")
                .update();
    }

    @Test
    void returnsLatestVersionWithExactSpecFieldsAndOmitsAbsentOptionals() throws Exception {
        UUID axisId = UUID.fromString("20000000-0000-4000-8000-000000000001");
        insertVersion(90001L, "t32-v1");
        insertVersion(90002L, "t32-v2");
        insertVersion(90003L, "t32-v3");
        insertSchema(
                90001L,
                "bearing",
                """
                {
                  "specType": "bearing",
                  "nodes": [{"label": "Old", "description": "이전 판본"}],
                  "relations": [],
                  "properties": [],
                  "units": []
                }
                """);
        insertSchema(
                90002L,
                "bearing",
                """
                {
                  "specType": "bearing",
                  "extra": "ignored",
                  "nodes": [{"label": "Product", "description": "게시 품목"}],
                  "relations": [{"type": "HAS_SPEC", "from": "Product", "to": "Spec"}],
                  "properties": [
                    {
                      "owner": "Spec",
                      "name": "외경(OD)",
                      "axisId": "%s",
                      "dataType": "number",
                      "unit": "mm",
                      "allowedValues": ["SUS304", "SUS316"]
                    },
                    {
                      "owner": "Spec",
                      "name": "내경",
                      "dataType": "number"
                    }
                  ],
                  "units": [{"canonicalUnit": "mm", "aliases": ["밀리미터", "MM"]}]
                }
                """
                        .formatted(axisId));
        insertSchema(
                90003L,
                "valve",
                """
                {
                  "specType": "valve",
                  "nodes": [{"label": "Valve", "description": "다른 스펙"}],
                  "relations": [],
                  "properties": [],
                  "units": []
                }
                """);

        mvc.perform(get("/tools/v1/specs/bearing/schema").header("X-Pr-Line-Id", LINE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.graphSchemaVersionId").value(90002))
                .andExpect(jsonPath("$.data.specType").value("bearing"))
                .andExpect(jsonPath("$.data.extra").doesNotExist())
                .andExpect(jsonPath("$.data.nodes[0].label").value("Product"))
                .andExpect(jsonPath("$.data.nodes[0].description").value("게시 품목"))
                .andExpect(jsonPath("$.data.relations[0].type").value("HAS_SPEC"))
                .andExpect(jsonPath("$.data.relations[0].from").value("Product"))
                .andExpect(jsonPath("$.data.relations[0].to").value("Spec"))
                .andExpect(jsonPath("$.data.properties[0].owner").value("Spec"))
                .andExpect(jsonPath("$.data.properties[0].name").value("외경(OD)"))
                .andExpect(jsonPath("$.data.properties[0].axisId").value(axisId.toString()))
                .andExpect(jsonPath("$.data.properties[0].dataType").value("number"))
                .andExpect(jsonPath("$.data.properties[0].unit").value("mm"))
                .andExpect(jsonPath("$.data.properties[0].allowedValues[0]").value("SUS304"))
                .andExpect(jsonPath("$.data.properties[0].allowedValues[1]").value("SUS316"))
                .andExpect(jsonPath("$.data.properties[1].name").value("내경"))
                .andExpect(jsonPath("$.data.properties[1].axisId").doesNotExist())
                .andExpect(jsonPath("$.data.properties[1].unit").doesNotExist())
                .andExpect(jsonPath("$.data.properties[1].allowedValues").doesNotExist())
                .andExpect(jsonPath("$.data.units[0].canonicalUnit").value("mm"))
                .andExpect(jsonPath("$.data.units[0].aliases[0]").value("밀리미터"))
                .andExpect(jsonPath("$.data.units[0].aliases[1]").value("MM"));
    }

    @Test
    void missingOrBlankOrNulSpecTypeReturnsNotFound() throws Exception {
        mvc.perform(get("/tools/v1/specs/unknown/schema").header("X-Pr-Line-Id", LINE))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

        mvc.perform(get("/tools/v1/specs/ /schema").header("X-Pr-Line-Id", LINE))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

        assertThatThrownBy(() -> schemas.read("bearing\u0000x"))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code())
                .isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    void emptyListsInSchemaDocAreReturnedAsEmptyArrays() throws Exception {
        insertVersion(90010L, "t32-empty");
        insertSchema(
                90010L,
                "gasket",
                """
                {
                  "specType": "gasket",
                  "nodes": [],
                  "relations": [],
                  "properties": [],
                  "units": []
                }
                """);

        mvc.perform(get("/tools/v1/specs/gasket/schema").header("X-Pr-Line-Id", LINE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.graphSchemaVersionId").value(90010))
                .andExpect(jsonPath("$.data.specType").value("gasket"))
                .andExpect(jsonPath("$.data.nodes").isEmpty())
                .andExpect(jsonPath("$.data.relations").isEmpty())
                .andExpect(jsonPath("$.data.properties").isEmpty())
                .andExpect(jsonPath("$.data.units").isEmpty());
    }

    private void insertVersion(long id, String tag) {
        jdbc.sql(
                        "INSERT INTO common_mirror.graph_schema_version (graph_schema_version_id, version_tag) VALUES (?, ?)")
                .params(id, tag)
                .update();
    }

    private void insertSchema(long versionId, String specType, String doc) {
        jdbc.sql(
                        "INSERT INTO common_mirror.graph_spec_schema (graph_schema_version_id, spec_type, schema_doc) VALUES (?, ?, ?::jsonb)")
                .params(versionId, specType, doc)
                .update();
    }
}
