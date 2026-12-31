package com.venfit.backend.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

class NulCharsTests {

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "\"a\\u0000\" | true",
                "{\"a\\u0000\":1} | true",
                "{\"a\":[1,{\"b\":[\"\\u0000\"]}]} | true",
                "{\"a\\\\u0000\":[\"\\\\u0000\",1,null]} | false"
            })
    void findsOnlyTheRealCharacter(String json, boolean found) {
        assertThat(NulChars.in(JsonMapper.shared().readTree(json))).isEqualTo(found);
    }
}
