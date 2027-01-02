package com.venfit.backend.graph;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/** T-32. 중앙에서 동기화한 스펙 스키마(common_mirror.graph_spec_schema)를 업무 DB에서 조회한다. */
@Service
class SpecSchemas {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    SpecSchemas(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    record Schema(
            long graphSchemaVersionId,
            String specType,
            List<Node> nodes,
            List<Relation> relations,
            List<Property> properties,
            List<Unit> units) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Node(String label, String description) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Relation(String type, String from, String to) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Property(
            String owner,
            String name,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID axisId,
            String dataType,
            @JsonInclude(JsonInclude.Include.NON_NULL) String unit,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<Object> allowedValues) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Unit(String canonicalUnit, List<String> aliases) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record SchemaDoc(
            List<Node> nodes,
            List<Relation> relations,
            List<Property> properties,
            List<Unit> units) {}

    private record Row(long graphSchemaVersionId, String specType, String schemaDoc) {}

    // shortcut: app_config 스키마 캐시 키 규격은 #20 동기화 확정 전이라 common_mirror.graph_spec_schema에서 직접 읽음, #20
    // 확정 시 캐시 연계 검토
    Schema read(String specType) {
        if (specType == null || specType.isBlank() || specType.indexOf('\0') >= 0) {
            throw notFound();
        }
        Row row =
                jdbc.sql(
                                """
                                SELECT s.graph_schema_version_id, s.spec_type, s.schema_doc::text AS schema_doc
                                FROM common_mirror.graph_spec_schema s
                                JOIN common_mirror.graph_schema_version v
                                  ON v.graph_schema_version_id = s.graph_schema_version_id
                                WHERE s.spec_type = :specType
                                ORDER BY s.graph_schema_version_id DESC
                                LIMIT 1
                                """)
                        .param("specType", specType)
                        .query(Row.class)
                        .optional()
                        .orElseThrow(SpecSchemas::notFound);
        SchemaDoc doc = json.readValue(row.schemaDoc(), SchemaDoc.class);
        return new Schema(
                row.graphSchemaVersionId(),
                row.specType(),
                doc.nodes() == null ? List.of() : doc.nodes(),
                doc.relations() == null ? List.of() : doc.relations(),
                doc.properties() == null ? List.of() : doc.properties(),
                doc.units() == null ? List.of() : doc.units());
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "스펙 스키마를 찾을 수 없습니다.");
    }
}
