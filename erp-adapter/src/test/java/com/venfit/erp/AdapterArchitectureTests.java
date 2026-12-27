package com.venfit.erp;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import org.springframework.web.bind.annotation.RestController;

@AnalyzeClasses(packages = "com.venfit.erp", importOptions = ImportOption.DoNotIncludeTests.class)
class AdapterArchitectureTests {

    @ArchTest
    static final ArchRule webAndPortNeverDependOnConnectorsOrMail =
            noClasses()
                    .that()
                    .resideInAnyPackage("..web..", "..port..")
                    .should()
                    .dependOnClassesThat()
                    .resideInAnyPackage("..connector..", "..mail..");

    @ArchTest
    static final ArchRule vdfNeverDependsOnDodam =
            noClasses()
                    .that()
                    .resideInAPackage("..connector.vdf..")
                    .should()
                    .dependOnClassesThat()
                    .resideInAPackage("..connector.dodam..");

    @ArchTest
    static final ArchRule dodamNeverDependsOnVdf =
            noClasses()
                    .that()
                    .resideInAPackage("..connector.dodam..")
                    .should()
                    .dependOnClassesThat()
                    .resideInAPackage("..connector.vdf..");

    @ArchTest
    static final ArchRule mailpitNeverDependsOnConnectors =
            noClasses()
                    .that()
                    .resideInAPackage("..mail.mailpit..")
                    .should()
                    .dependOnClassesThat()
                    .resideInAPackage("..connector..");

    @ArchTest
    static final ArchRule restControllersLiveOnlyInWeb =
            classes()
                    .that()
                    .areAnnotatedWith(RestController.class)
                    .should()
                    .resideInAPackage("..web..");

    @ArchTest
    static final ArchRule adapterHasNoDatabaseOrAws =
            noClasses()
                    .should()
                    .dependOnClassesThat()
                    .resideInAnyPackage(
                            "java.sql..",
                            "javax.sql..",
                            "org.springframework.jdbc..",
                            "jakarta.persistence..",
                            "software.amazon.awssdk..")
                    .because("ERP 어댑터는 DB와 AWS 권한이 없고, 저장과 이벤트 발행은 백엔드가 한다");

    @ArchTest static final ArchRule logsGoThroughLogger = NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS;
}
