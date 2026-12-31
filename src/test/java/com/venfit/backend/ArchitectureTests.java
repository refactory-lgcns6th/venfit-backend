package com.venfit.backend;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

/** AGENTS.md와 12/26 개발 가이드라인의 규칙 중 import로 확인할 수 있는 것. 규칙을 바꾸려면 AGENTS.md와 함께 고친다. */
class ArchitectureTests {

    static final JavaClasses CLASSES =
            new ClassFileImporter()
                    .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                    .importPackages("com.venfit.backend");

    @Test
    void mailGoesThroughErpAdapter() {
        noClasses()
                .should()
                .dependOnClassesThat()
                .resideInAPackage("org.springframework.mail..")
                .orShould()
                .dependOnClassesThat()
                .haveFullyQualifiedName("jakarta.mail.Transport")
                .because("메일은 ERP 어댑터만 보낸다. 받은 메일을 해석하는 jakarta.mail은 쓸 수 있다")
                .check(CLASSES);
    }

    /** 정해진 통신을 새로 구현하면 그 패키지를 여기에 더한다. 정해지지 않은 경로는 인프라와 먼저 정한다. */
    @Test
    void onlyKnownPackagesCallOut() {
        noClasses()
                .that()
                .resideOutsideOfPackages(
                        "..erpclient..",
                        "..auth..",
                        "..agentclient..",
                        "..backend.web..",
                        "..backend.search..")
                .should()
                .dependOnClassesThat()
                .haveNameMatching(
                        "org\\.springframework\\.web\\.client\\.(RestClient|RestTemplate|RestOperations)(\\$.*)?"
                                + "|org\\.springframework\\.web\\.service\\..*"
                                + "|java\\.net\\.http\\..*|java\\.net\\.(Http)?URLConnection"
                                + "|javax\\.net\\.ssl\\.HttpsURLConnection")
                .because("바깥 통신은 정해진 경로만 쓴다. 정해진 경로를 구현한 것이면 이 테스트에 패키지를 더한다")
                .check(CLASSES);
    }

    @Test
    void noStaticAwsKeysOrOpenAi() {
        noClasses()
                .should()
                .dependOnClassesThat()
                .resideInAPackage("com.openai..")
                .orShould()
                .dependOnClassesThat()
                .haveNameMatching(
                        "software\\.amazon\\.awssdk\\.auth\\.credentials\\."
                                + "(StaticCredentialsProvider|AwsBasicCredentials|AwsSessionCredentials)")
                .because("AWS는 기본 자격 증명 체인만, 모델은 Bedrock만 쓴다")
                .check(CLASSES);
    }

    @Test
    void logsGoThroughLogger() {
        NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS.check(CLASSES);
    }
}
