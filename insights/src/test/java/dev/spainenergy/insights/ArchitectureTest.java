package dev.spainenergy.insights;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(packages = "dev.spainenergy.insights", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    @ArchTest
    static final ArchRule onlyAdaptersDependOnAwsOrLangChain4j = noClasses()
            .that()
            .resideOutsideOfPackage("..adapters..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("software.amazon..", "com.amazonaws..", "dev.langchain4j..");

    /** #42: JDBC (the Trino reader) is an adapter concern, like the AWS SDK. */
    @ArchTest
    static final ArchRule onlyAdaptersUseJdbc = noClasses()
            .that()
            .resideOutsideOfPackage("..adapters..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("java.sql..", "io.trino..");

    @ArchTest
    static final ArchRule applicationAndPortsDoNotDependOnAdapters = noClasses()
            .that()
            .resideInAnyPackage("..application..", "..ports..")
            .should()
            .dependOnClassesThat()
            .resideInAPackage("..adapters..");

    @ArchTest
    static final ArchRule layersAreFreeOfCycles =
            slices().matching("dev.spainenergy.insights.(*)..").should().beFreeOfCycles();
}
