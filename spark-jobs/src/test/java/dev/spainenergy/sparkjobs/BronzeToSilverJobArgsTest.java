package dev.spainenergy.sparkjobs;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Argument validation for {@link BronzeToSilverJob}. These tests pass a {@code null} SparkSession on purpose:
 * bad arguments must be rejected before the job touches Spark or reads bronze, so no session is needed.
 */
class BronzeToSilverJobArgsTest {

    @TempDir
    Path tmp;

    @Test
    void failsBeforeReadingBronzeWhenDateIsMissing() {
        String[] args = {
            "--bronze-root", tmp.resolve("does-not-exist").toString(),
            "--catalog", "hadoop",
            "--warehouse", tmp.resolve("warehouse").toString()
        };

        assertThrows(IllegalArgumentException.class, () -> BronzeToSilverJob.run(null, args));
    }

    @Test
    void failsBeforeReadingBronzeWhenDateFlagHasNoValue() {
        String[] args = {
            "--bronze-root",
            tmp.resolve("does-not-exist").toString(),
            "--catalog",
            "hadoop",
            "--warehouse",
            tmp.resolve("warehouse").toString(),
            "--date"
        };

        assertThrows(IllegalArgumentException.class, () -> BronzeToSilverJob.run(null, args));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "27-11-2026",
                "2026/11/27",
                "2026-11-27T00:00",
                "2026-13-01",
                "2026-02-30",
                "+10000-01-01",
                "yesterday"
            })
    void failsBeforeReadingBronzeWhenDateIsMalformed(String date) {
        String[] args = {
            "--date",
            date,
            "--bronze-root",
            tmp.resolve("does-not-exist").toString(),
            "--catalog",
            "hadoop",
            "--warehouse",
            tmp.resolve("warehouse").toString()
        };

        assertThrows(IllegalArgumentException.class, () -> BronzeToSilverJob.run(null, args));
    }

    @Test
    void failsBeforeReadingBronzeWhenCatalogIsUnknown() {
        String[] args = {
            "--date",
            "2026-11-27",
            "--bronze-root",
            tmp.resolve("does-not-exist").toString(),
            "--catalog",
            "oracle",
            "--warehouse",
            tmp.resolve("warehouse").toString()
        };

        assertThrows(IllegalArgumentException.class, () -> BronzeToSilverJob.run(null, args));
    }
}
