package dev.spainenergy.domain;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import dev.spainenergy.domain.archfixtures.ReadsFile;
import dev.spainenergy.domain.archfixtures.TakesFile;
import dev.spainenergy.domain.archfixtures.UsesAwsLambda;
import dev.spainenergy.domain.archfixtures.UsesAwsSdk;
import dev.spainenergy.domain.archfixtures.UsesFileChannel;
import dev.spainenergy.domain.archfixtures.UsesHadoop;
import dev.spainenergy.domain.archfixtures.UsesHttpClient;
import dev.spainenergy.domain.archfixtures.UsesIceberg;
import dev.spainenergy.domain.archfixtures.UsesInMemoryJavaIo;
import dev.spainenergy.domain.archfixtures.UsesNioFiles;
import dev.spainenergy.domain.archfixtures.UsesRandomAccessFile;
import dev.spainenergy.domain.archfixtures.UsesSpark;
import dev.spainenergy.domain.archfixtures.UsesUri;
import dev.spainenergy.domain.archfixtures.WritesFile;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The domain stays pure: no AWS, Spark, Hadoop, Iceberg, java.net, java.nio.file, java.nio.channels, or file I/O
 * from java.io.
 * The negative tests import deliberately violating classes from test sources to prove the rule bites.
 */
class DomainArchitectureTest {

    private static final Set<String> JAVA_IO_FILE_CLASSES = Set.of(
            "java.io.File",
            "java.io.FileDescriptor",
            "java.io.FileFilter",
            "java.io.FilenameFilter",
            "java.io.FileInputStream",
            "java.io.FileOutputStream",
            "java.io.FileReader",
            "java.io.FileWriter",
            "java.io.FilePermission",
            "java.io.RandomAccessFile");

    private static final DescribedPredicate<JavaClass> JAVA_IO_FILE_OR_NETWORK_IO = DescribedPredicate.describe(
            "do file or network I/O in java.io", c -> JAVA_IO_FILE_CLASSES.contains(c.getName()));

    static final ArchRule DOMAIN_IS_PURE = noClasses()
            .that()
            .resideInAPackage("dev.spainenergy.domain..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                    "software.amazon..",
                    "com.amazonaws..",
                    "org.apache.spark..",
                    "org.apache.hadoop..",
                    "org.apache.iceberg..",
                    "java.net..",
                    "java.nio.file..",
                    "java.nio.channels..")
            .orShould()
            .dependOnClassesThat(JAVA_IO_FILE_OR_NETWORK_IO);

    // Criterion 1: the rule holds for the production domain classes.

    @Test
    void domainClassesDoNotDependOnInfrastructureNetworkOrFileIo() {
        JavaClasses production = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("dev.spainenergy.domain");

        assertTrue(production.contain(SpanishDay.class), "import must see the production domain classes");
        assertTrue(production.contain(Megawatts.class), "import must see the production domain classes");

        DOMAIN_IS_PURE.check(production);
    }

    // Criterion 1: negative test, the rule catches violating classes.

    @ParameterizedTest
    @ValueSource(
            classes = {
                UsesUri.class,
                UsesHttpClient.class,
                ReadsFile.class,
                WritesFile.class,
                TakesFile.class,
                UsesRandomAccessFile.class,
                UsesNioFiles.class,
                UsesFileChannel.class,
                UsesAwsSdk.class,
                UsesAwsLambda.class,
                UsesSpark.class,
                UsesHadoop.class,
                UsesIceberg.class
            })
    void ruleRejectsDomainClassThatDependsOnForbiddenPackage(Class<?> violator) {
        JavaClasses classes = new ClassFileImporter().importClasses(violator);

        AssertionError error = assertThrows(AssertionError.class, () -> DOMAIN_IS_PURE.check(classes));

        assertTrue(
                error.getMessage().contains(violator.getName()),
                "violation report should name " + violator.getName() + ": " + error.getMessage());
    }

    @Test
    void ruleAllowsJavaIoTypesThatDoNoFileOrNetworkIo() {
        JavaClasses classes = new ClassFileImporter().importClasses(UsesInMemoryJavaIo.class);

        assertDoesNotThrow(() -> DOMAIN_IS_PURE.check(classes));
    }
}
