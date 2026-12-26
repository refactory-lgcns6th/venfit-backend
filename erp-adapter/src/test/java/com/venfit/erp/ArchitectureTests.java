package com.venfit.erp;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

/** AGENTS.md의 공통 구현 규칙 중 import로 확인할 수 있는 것. 규칙을 바꾸려면 AGENTS.md와 함께 고친다. */
class ArchitectureTests {

    static final JavaClasses CLASSES =
            new ClassFileImporter()
                    .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                    .importPackages("com.venfit.erp");

    @Test
    void adapterHasNoDatabaseOrAws() {
        noClasses()
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "java.sql..",
                        "javax.sql..",
                        "org.springframework.jdbc..",
                        "jakarta.persistence..",
                        "software.amazon.awssdk..")
                .because("ERP 어댑터는 DB와 AWS 권한이 없고, 저장과 이벤트 발행은 백엔드가 한다")
                .check(CLASSES);
    }

    @Test
    void logsGoThroughLogger() {
        NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS.check(CLASSES);
    }
}
