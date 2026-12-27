package com.venfit.erp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.venfit.erp.connector.dodam.DodamApi;
import com.venfit.erp.connector.vdf.VdfApi;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

class DodamConfigTests {

    @Test
    void loadsOnlySelectedErpAdapter() {
        try (var vdf = start("--venfit.erp.type=VDF")) {
            assertTrue(vdf.getBeansOfType(VdfApi.class).size() == 1);
            assertTrue(vdf.getBeansOfType(DodamApi.class).isEmpty());
        }
        try (var dodam =
                start(
                        "--venfit.erp.type=DODAM",
                        "--venfit.erp.site-code=IC",
                        "--venfit.mail.address=procurement@dodam.example",
                        "--spring.http.serviceclient.dodam.base-url=http://127.0.0.1:8201",
                        "--spring.http.serviceclient.mailpit.base-url=http://127.0.0.1:8025")) {
            assertTrue(dodam.getBeansOfType(DodamApi.class).size() == 1);
            assertTrue(dodam.getBeansOfType(VdfApi.class).isEmpty());
        }
    }

    @Test
    void refusesUnsupportedErpTypeOrInvalidSiteCode() {
        assertThrows(RuntimeException.class, () -> start("--venfit.erp.type=OTHER"));
        assertThrows(RuntimeException.class, () -> start("--venfit.erp.connector=OTHER"));
        assertThrows(
                RuntimeException.class,
                () -> start("--venfit.erp.connector=VDF", "--venfit.mail.connector=UNKNOWN"));
        assertThrows(
                RuntimeException.class,
                () ->
                        start(
                                "--venfit.erp.type=DODAM",
                                "--venfit.erp.site-code=",
                                "--venfit.mail.address=procurement@dodam.example",
                                "--spring.http.serviceclient.dodam.base-url=http://127.0.0.1:8201",
                                "--spring.http.serviceclient.mailpit.base-url=http://127.0.0.1:8025"));
        assertThrows(
                RuntimeException.class,
                () ->
                        start(
                                "--venfit.erp.type=DODAM",
                                "--venfit.erp.site-code=IC/BAD",
                                "--venfit.mail.address=procurement@dodam.example",
                                "--spring.http.serviceclient.dodam.base-url=http://127.0.0.1:8201",
                                "--spring.http.serviceclient.mailpit.base-url=http://127.0.0.1:8025"));
        assertFalse("IC/BAD".matches("[A-Za-z0-9_-]+"));
    }

    @Test
    void refusesDodamStartupWhenRequiredAddressesOrUrlsAreBlank() {
        assertThrows(
                RuntimeException.class,
                () ->
                        start(
                                "--venfit.erp.type=DODAM",
                                "--venfit.erp.site-code=IC",
                                "--spring.http.serviceclient.dodam.base-url=http://127.0.0.1:8201",
                                "--spring.http.serviceclient.mailpit.base-url=http://127.0.0.1:8025"));
        assertThrows(
                RuntimeException.class,
                () ->
                        start(
                                "--venfit.erp.type=DODAM",
                                "--venfit.erp.site-code=IC",
                                "--venfit.mail.address=procurement@dodam.example",
                                "--spring.http.serviceclient.mailpit.base-url=http://127.0.0.1:8025"));
        assertThrows(
                RuntimeException.class,
                () ->
                        start(
                                "--venfit.erp.type=DODAM",
                                "--venfit.erp.site-code=IC",
                                "--venfit.mail.address=procurement@dodam.example",
                                "--spring.http.serviceclient.dodam.base-url=http://127.0.0.1:8201"));
    }

    private static org.springframework.context.ConfigurableApplicationContext start(
            String... args) {
        return new SpringApplicationBuilder(ErpApplication.class)
                .web(WebApplicationType.NONE)
                .run(args);
    }
}
