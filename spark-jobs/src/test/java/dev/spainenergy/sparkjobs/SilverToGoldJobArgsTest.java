package dev.spainenergy.sparkjobs;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Argument validation for {@link SilverToGoldJob}. A {@code null} SparkSession is passed on purpose: bad
 * arguments must be rejected before the job touches Spark or reads silver, so no session is needed.
 */
class SilverToGoldJobArgsTest {

    @TempDir
    Path tmp;

    private String warehouse() {
        return tmp.resolve("warehouse").toString();
    }

    private void assertRejected(String... args) {
        assertThrows(IllegalArgumentException.class, () -> SilverToGoldJob.run(null, args));
    }

    @Test
    void failsBeforeReadingSilverWhenDateIsMissing() {
        assertRejected("--catalog", "hadoop", "--warehouse", warehouse());
    }

    @Test
    void failsBeforeReadingSilverWhenDateFlagHasNoValue() {
        assertRejected("--catalog", "hadoop", "--warehouse", warehouse(), "--date");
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
    void failsBeforeReadingSilverWhenDateIsMalformed(String date) {
        assertRejected("--date", date, "--catalog", "hadoop", "--warehouse", warehouse());
    }

    @Test
    void failsBeforeReadingSilverWhenCatalogIsMissing() {
        assertRejected("--date", "2026-11-27", "--warehouse", warehouse());
    }

    @Test
    void failsBeforeReadingSilverWhenCatalogIsUnknown() {
        assertRejected("--date", "2026-11-27", "--catalog", "oracle", "--warehouse", warehouse());
    }

    @Test
    void failsBeforeReadingSilverWhenWarehouseIsMissing() {
        assertRejected("--date", "2026-11-27", "--catalog", "hadoop");
    }

    @Test
    void failsBeforeReadingSilverWhenWarehouseFlagHasNoValue() {
        assertRejected("--date", "2026-11-27", "--catalog", "hadoop", "--warehouse");
    }

    @Test
    void failsBeforeReadingSilverWhenBronzeRootIsGiven() {
        assertRejected(
                "--date",
                "2026-11-27",
                "--bronze-root",
                tmp.resolve("bronze").toString(),
                "--catalog",
                "hadoop",
                "--warehouse",
                warehouse());
    }

    @Test
    void failsBeforeReadingSilverWhenAnUnknownFlagIsGiven() {
        assertRejected("--date", "2026-11-27", "--catalog", "hadoop", "--warehouse", warehouse(), "--force", "true");
    }

    @Test
    void failsBeforeReadingSilverWhenAFlagIsRepeated() {
        assertRejected(
                "--date", "2026-11-27", "--date", "2026-11-26", "--catalog", "hadoop", "--warehouse", warehouse());
    }
}
