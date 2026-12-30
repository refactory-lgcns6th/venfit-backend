package com.venfit.backend.auth;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** 두 파드가 함께 쓰는 로그인 세션(venfit_auth.login_session). 쿠키 원문은 저장하지 않고 해시로만 찾는다. */
@Component
class LoginSessions {

    private static final String ALIVE =
            "last_activity_at > statement_timestamp() - interval '30 minutes' AND created_at > statement_timestamp() - interval '10 hours'";

    private static final String ACTIVE =
            " WHERE tenant_id = ? AND session_key_hash = ? AND " + ALIVE;

    private final JdbcClient jdbc;

    private final TokenCipher cipher;

    private final JsonMapper json;

    private final UUID tenantId;

    private final SecureRandom random = new SecureRandom();

    LoginSessions(
            JdbcClient jdbc,
            TokenCipher cipher,
            JsonMapper json,
            @Value("${venfit.tenant-id}") UUID tenantId) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.json = json;
        this.tenantId = tenantId;
    }

    /** 새 세션의 쿠키 값을 돌려준다. 끝난 세션의 토큰이 남지 않게 이때 함께 지운다. */
    @Transactional
    String create(String empNo, Tokens tokens) {
        jdbc.sql(
                        "DELETE FROM venfit_auth.login_session WHERE last_activity_at <= now() - interval '30 minutes' OR created_at <= now() - interval '10 hours'")
                .update();
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String id = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        byte[] hash = hash(id);
        jdbc.sql(
                        "INSERT INTO venfit_auth.login_session (tenant_id, session_key_hash, emp_no, token_ciphertext) VALUES (?, ?, ?, ?)")
                .params(tenantId, hash, empNo, seal(tokens, hash))
                .update();
        return id;
    }

    /** 유효한 세션이면 활동 시각을 지금으로 바꾸고 돌려준다. 끝난 세션은 되살리지 않는다. */
    Optional<Session> touch(String id) {
        byte[] hash = hash(id);
        return jdbc.sql(
                        "UPDATE venfit_auth.login_session SET last_activity_at = statement_timestamp()"
                                + ACTIVE
                                + " RETURNING emp_no, token_ciphertext")
                .params(tenantId, hash)
                .query((rs, i) -> open(rs.getString(1), rs.getBytes(2), hash))
                .optional()
                .flatMap(s -> s);
    }

    /** 유효한 세션이면 돌려준다. 활동 시각은 바꾸지 않는다. */
    Optional<Session> find(String id) {
        return find(hash(id));
    }

    private Optional<Session> find(byte[] hash) {
        return jdbc.sql("SELECT emp_no, token_ciphertext FROM venfit_auth.login_session" + ACTIVE)
                .params(tenantId, hash)
                .query((rs, i) -> open(rs.getString(1), rs.getBytes(2), hash))
                .optional()
                .flatMap(s -> s);
    }

    /**
     * 토큰만 바꾸고 활동 시각은 그대로 둔다. 로그인 서버가 느려도 DB 연결이 묶이지 않게 잠그지 않고 부른 뒤, 그사이 바뀌지 않았을 때만 저장한다. 다른 요청이 먼저
     * 갱신했으면 그 토큰을, 로그아웃했으면 빈 값을 돌려준다. shortcut: 갱신 토큰을 한 번만 쓰게 한 로그인 서버에서는 동시에 갱신할 때 로그아웃될 수 있다. 그런
     * 고객사가 생기면 세션마다 한 요청만 갱신하게 한다.
     */
    Optional<Session> renew(String id, Session old, UnaryOperator<Tokens> refresh) {
        return renew(hash(id), old, refresh);
    }

    Optional<Session> renew(byte[] hash, Session old, UnaryOperator<Tokens> refresh) {
        try {
            Tokens renewed = refresh.apply(old.tokens());
            byte[] sealed = seal(renewed, hash);
            int updated =
                    jdbc.sql(
                                    "UPDATE venfit_auth.login_session SET token_ciphertext = ? WHERE tenant_id = ? AND session_key_hash = ? AND token_ciphertext = ?")
                            .params(sealed, tenantId, hash, old.sealed())
                            .update();
            if (updated == 1) {
                return Optional.of(new Session(old.empNo(), renewed, sealed));
            }
        } catch (ApiException e) {
            if (e.code() != ErrorCode.AUTH_REQUIRED) {
                throw e;
            }
        }
        return find(hash).filter(s -> !Arrays.equals(s.sealed(), old.sealed()));
    }

    /** 이 직원의 유효한 세션. 최근에 쓴 것부터. 활동 시각은 바꾸지 않는다. */
    List<Active> active(String empNo) {
        return jdbc
                .sql(
                        "SELECT session_key_hash, token_ciphertext FROM venfit_auth.login_session WHERE tenant_id = ? AND emp_no = ? AND "
                                + ALIVE
                                + " ORDER BY last_activity_at DESC")
                .params(tenantId, empNo)
                .query((rs, i) -> {
                    byte[] hash = rs.getBytes(1);
                    return open(empNo, rs.getBytes(2), hash).map(s -> new Active(hash, s));
                })
                .list()
                .stream()
                .flatMap(Optional::stream)
                .toList();
    }

    void delete(String id) {
        jdbc.sql(
                        "DELETE FROM venfit_auth.login_session WHERE tenant_id = ? AND session_key_hash = ?")
                .params(tenantId, hash(id))
                .update();
    }

    /** 로그아웃할 때 회사 로그인도 끝낼지. 설정이 없으면 끝낸다. */
    boolean endsIdpSession() {
        return jdbc.sql(
                        "SELECT COALESCE((value ->> 'idpLogout')::boolean, true) FROM venfit.app_config WHERE tenant_id = ? AND config_key = 'auth/logout'")
                .param(tenantId)
                .query(Boolean.class)
                .optional()
                .orElse(true);
    }

    private byte[] seal(Tokens tokens, byte[] hash) {
        return cipher.encrypt(json.writeValueAsBytes(tokens), hash);
    }

    /** 암호화 키가 바뀌어 풀 수 없으면 끝난 세션으로 본다. */
    private Optional<Session> open(String empNo, byte[] sealed, byte[] hash) {
        try {
            return Optional.of(
                    new Session(
                            empNo,
                            json.readValue(cipher.decrypt(sealed, hash), Tokens.class),
                            sealed));
        } catch (GeneralSecurityException e) {
            return Optional.empty();
        }
    }

    private static byte[] hash(String id) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    record Session(String empNo, Tokens tokens, byte[] sealed) {}

    record Active(byte[] hash, Session session) {}

    /** 로그에 실수로 찍혀도 토큰이 나오지 않게 한다. */
    record Tokens(String access, String refresh) {
        @Override
        public String toString() {
            return "Tokens[***]";
        }
    }
}
