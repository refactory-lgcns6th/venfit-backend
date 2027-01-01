package com.venfit.sync;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/** 서명을 확인한 배포 목록(C-01). */
record Manifest(
        @JsonProperty("bundle_version") long bundleVersion,
        @JsonProperty("created_at") Instant createdAt,
        Map<String, Dataset> datasets,
        List<Schema> schemas) {

    record Schema(@JsonProperty("spec_type") String specType, String key, String sha256) {}

    record Dataset(
            Entry full,
            List<Entry> deltas,
            @JsonProperty("model_id") String modelId,
            Integer dimension) {

        long latest() {
            return deltas.isEmpty() ? full.version() : deltas.getLast().version();
        }

        /** 적용한 버전 다음에 받을 파일. 처음이거나 변경분만으로 이을 수 없으면 전체본부터다. */
        List<Entry> after(long applied) {
            var entries = new ArrayList<Entry>();
            if (applied < full.version()) {
                entries.add(full);
            }
            deltas.stream().filter(delta -> delta.version() > applied).forEach(entries::add);
            return entries;
        }
    }

    record Entry(
            long version,
            String key,
            String sha256,
            List<String> labels,
            @JsonProperty("relationship_types") List<String> relationshipTypes,
            @JsonProperty("node_count") Long nodeCount,
            @JsonProperty("relationship_count") Long relationshipCount) {
        Entry(long version, String key, String sha256) {
            this(version, key, sha256, null, null, null, null);
        }
    }

    private record Envelope(String payload, SignatureValue signature) {}

    private record SignatureValue(String alg, @JsonProperty("key_id") String keyId, String value) {}

    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                    .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                    .build();

    /** payload를 푼 바이트 그대로 서명을 확인하고 돌려준다. */
    static byte[] verify(byte[] manifest, String alg, String keyId, PublicKey key) {
        try {
            Envelope envelope = JSON.readValue(manifest, Envelope.class);
            if (!alg.equals(envelope.signature().alg())
                    || !keyId.equals(envelope.signature().keyId())) {
                throw SyncException.central("배포 목록의 서명 방식이나 서명 키가 설정과 다르다");
            }
            byte[] payload = Base64.getDecoder().decode(envelope.payload());
            Signature signature = Signature.getInstance("SHA256withECDSA");
            signature.initVerify(key);
            signature.update(payload);
            if (!signature.verify(Base64.getDecoder().decode(envelope.signature().value()))) {
                throw SyncException.central("배포 목록의 서명이 맞지 않는다");
            }
            return payload;
        } catch (JacksonException
                | GeneralSecurityException
                | IllegalArgumentException
                | NullPointerException e) {
            throw SyncException.central("배포 목록의 서명을 확인할 수 없다");
        }
    }

    /** 서명을 확인한 바이트만 넣는다. */
    static Manifest parse(byte[] payload) {
        try {
            Manifest read = JSON.readValue(payload, Manifest.class);
            read.validate();
            return read;
        } catch (JacksonException | NullPointerException e) {
            throw SyncException.central("배포 목록의 형식이 틀리다");
        }
    }

    private void validate() {
        boolean ok = bundleVersion > 0 && createdAt != null;
        for (Dataset dataset : datasets.values()) {
            long expected = dataset.full().version();
            ok &= expected > 0;
            for (Entry delta : dataset.deltas()) {
                ok &= delta.version() == ++expected;
            }
        }
        if (!ok) {
            throw SyncException.central("배포 목록의 버전이 이어지지 않는다");
        }
        if (schemas != null) {
            RecommendationChecks.schemas(schemas);
        }
    }

    static PublicKey publicKey(String pem) {
        try {
            String base64 = pem.replaceAll("-----(BEGIN|END) PUBLIC KEY-----|\\s", "");
            return KeyFactory.getInstance("EC")
                    .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(base64)));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new SyncException(SyncException.Side.LOCAL, "공개 키 파일을 읽을 수 없다");
        }
    }
}
