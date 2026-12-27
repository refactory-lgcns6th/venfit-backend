package com.venfit.erp;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import org.springframework.web.bind.annotation.RestController;

@AnalyzeClasses(packages = "com.venfit.erp", importOptions = ImportOption.DoNotIncludeTests.class)
class AdapterArchitectureTests {

	@ArchTest
	static final ArchRule webAndPortNeverDependOnConnectorsOrMail = noClasses()
		.that().resideInAnyPackage("..web..", "..port..")
		.should().dependOnClassesThat().resideInAnyPackage("..connector..", "..mail..");

	@ArchTest
	static final ArchRule vdfNeverDependsOnDodam = noClasses()
		.that().resideInAPackage("..connector.vdf..")
		.should().dependOnClassesThat().resideInAPackage("..connector.dodam..");

	@ArchTest
	static final ArchRule dodamNeverDependsOnVdf = noClasses()
		.that().resideInAPackage("..connector.dodam..")
		.should().dependOnClassesThat().resideInAPackage("..connector.vdf..");

	@ArchTest
	static final ArchRule mailpitNeverDependsOnConnectors = noClasses()
		.that().resideInAPackage("..mail.mailpit..")
		.should().dependOnClassesThat().resideInAPackage("..connector..");

	@ArchTest
	static final ArchRule restControllersLiveOnlyInWeb = classes()
		.that().areAnnotatedWith(RestController.class)
		.should().resideInAPackage("..web..");

}
