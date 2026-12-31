package com.venfit.crawler;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(
        packages = "com.venfit.crawler",
        importOptions = ImportOption.DoNotIncludeTests.class)
class CrawlerArchitectureTests {

    @ArchTest
    static final ArchRule crawlerHasNoDatabaseOrAws =
            noClasses()
                    .should()
                    .dependOnClassesThat()
                    .resideInAnyPackage(
                            "java.sql..",
                            "javax.sql..",
                            "org.springframework.jdbc..",
                            "jakarta.persistence..",
                            "software.amazon.awssdk..")
                    .because("웹 탐색은 DB와 AWS 권한이 없고, 원문 보관은 백엔드가 한다");

    @ArchTest
    static final ArchRule jsoupOnlyParses =
            noClasses()
                    .should()
                    .callMethod(org.jsoup.Jsoup.class, "connect", String.class)
                    .because("주소 확인을 거치지 않고 바깥으로 나간다");

    @ArchTest static final ArchRule logsGoThroughLogger = NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS;
}
