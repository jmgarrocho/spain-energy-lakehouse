package dev.spainenergy.ingestion;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(packages = "dev.spainenergy.ingestion", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    @ArchTest
    static final ArchRule onlyAdaptersDependOnAws = noClasses()
            .that()
            .resideOutsideOfPackage("..adapters..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("software.amazon..", "com.amazonaws..");

    @ArchTest
    static final ArchRule applicationAndPortsDoNotDependOnAdapters = noClasses()
            .that()
            .resideInAnyPackage("..application..", "..ports..")
            .should()
            .dependOnClassesThat()
            .resideInAPackage("..adapters..");

    @ArchTest
    static final ArchRule layersAreFreeOfCycles =
            slices().matching("dev.spainenergy.ingestion.(*)..").should().beFreeOfCycles();
}
