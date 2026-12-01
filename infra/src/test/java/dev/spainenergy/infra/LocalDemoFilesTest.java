package dev.spainenergy.infra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Story #40: the local demo on Floci and Trino. The demo itself needs Docker, so it is never run here: these tests
 * only check, as plain text, the files the demo is made of (compose file, Trino catalog, scripts, README). The row
 * counts, the re-run, the AEMET branches and the cleanup are verified by running {@code scripts/local/demo.sh} and
 * {@code scripts/local/down.sh} by hand.
 *
 * <p>Paths are relative to the repo root, the parent of the {@code infra} working directory.
 */
class LocalDemoFilesTest {

    private static final Path ROOT = Path.of("..");
    private static final Path COMPOSE = ROOT.resolve("docker-compose.yml");
    private static final Path ICEBERG_CATALOG = ROOT.resolve("docker/trino/catalog/iceberg.properties");
    private static final Path DEMO = ROOT.resolve("scripts/local/demo.sh");
    private static final Path DOWN = ROOT.resolve("scripts/local/down.sh");
    private static final Path TRINO_QUERIES = ROOT.resolve("scripts/local/trino-queries.sh");
    private static final Path FLOCI_ENV = ROOT.resolve("scripts/floci/env.sh");
    private static final Path PARENT_POM = ROOT.resolve("pom.xml");
    private static final Path README = ROOT.resolve("README.md");
    private static final Path LOCAL_EMULATION = ROOT.resolve("docs/local-emulation.md");

    private static final Pattern SCRIPT_REF = Pattern.compile("scripts/(?:local|floci)/[\\w.-]+\\.sh");
    private static final Pattern ENV_SOURCE =
            Pattern.compile("^\\s*(?:\\.|source)\\s+\"?[^\\s\"]*scripts/floci/env\\.sh\"?");
    private static final Pattern AWS_OR_CDK_COMMAND = Pattern.compile("(?:^|[\\s;|&(`$])(?:aws|cdk)\\s+[a-z]");

    // ---------------------------------------------------------------- helpers

    private static String read(Path file) {
        if (!Files.isRegularFile(file)) {
            fail("missing file " + file.normalize());
        }
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> lines(Path file) {
        return read(file).lines().toList();
    }

    /** Lines without shell comments (whole-line {@code #} comments only; the shebang is a comment too). */
    private static List<String> codeLines(Path file) {
        return lines(file).stream().filter(l -> !l.strip().startsWith("#")).toList();
    }

    /**
     * The text of a script plus every {@code scripts/local/*.sh} or {@code scripts/floci/*.sh} it calls, recursively:
     * the demo may delegate a step (deploy, pipeline run) to an existing Floci script.
     */
    private static String withCalledScripts(Path script) {
        Set<Path> seen = new LinkedHashSet<>();
        List<Path> todo = new ArrayList<>(List.of(script.normalize()));
        StringBuilder all = new StringBuilder();
        while (!todo.isEmpty()) {
            Path next = todo.remove(0);
            if (!seen.add(next)) {
                continue;
            }
            String code = String.join("\n", codeLines(next));
            all.append(code).append('\n');
            Matcher m = SCRIPT_REF.matcher(code);
            while (m.find()) {
                Path called = ROOT.resolve(m.group()).normalize();
                if (Files.isRegularFile(called)) {
                    todo.add(called);
                }
            }
        }
        return all.toString();
    }

    /** The lines of one service under {@code services:}, by indentation (no YAML library in the test scope). */
    private static List<String> serviceBlock(String service) {
        List<String> compose = lines(COMPOSE);
        Pattern key = Pattern.compile("^(\\s+)" + Pattern.quote(service) + ":\\s*$");
        for (int i = 0; i < compose.size(); i++) {
            Matcher m = key.matcher(compose.get(i));
            if (m.matches()) {
                int indent = m.group(1).length();
                List<String> block = new ArrayList<>();
                for (int j = i + 1; j < compose.size(); j++) {
                    String line = compose.get(j);
                    if (!line.isBlank() && indentOf(line) <= indent) {
                        break;
                    }
                    block.add(line);
                }
                return block;
            }
        }
        fail("docker-compose.yml has no service '" + service + "'");
        return List.of();
    }

    private static int indentOf(String line) {
        int n = 0;
        while (n < line.length() && line.charAt(n) == ' ') {
            n++;
        }
        return n;
    }

    /** The {@code image:} of a service; {@code ${VAR:-default}} resolves to its default. */
    private static String image(String service) {
        for (String line : serviceBlock(service)) {
            String t = line.strip();
            if (t.startsWith("image:")) {
                String value = unquote(t.substring("image:".length()).strip());
                Matcher var = Pattern.compile("^\\$\\{\\w+:?-([^}]+)}$").matcher(value);
                return var.matches() ? var.group(1) : value;
            }
        }
        fail("service '" + service + "' has no image");
        return "";
    }

    private static String rawImage(String service) {
        for (String line : serviceBlock(service)) {
            String t = line.strip();
            if (t.startsWith("image:")) {
                return unquote(t.substring("image:".length()).strip());
            }
        }
        fail("service '" + service + "' has no image");
        return "";
    }

    private static String unquote(String s) {
        if (s.length() >= 2 && (s.startsWith("\"") && s.endsWith("\"") || s.startsWith("'") && s.endsWith("'"))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    /** Every short-syntax item under a {@code ports:} key of the compose file. */
    private static List<String> publishedPorts() {
        List<String> compose = lines(COMPOSE);
        List<String> ports = new ArrayList<>();
        for (int i = 0; i < compose.size(); i++) {
            String line = compose.get(i);
            if (!line.strip().equals("ports:")) {
                continue;
            }
            int indent = indentOf(line);
            for (int j = i + 1; j < compose.size(); j++) {
                String item = compose.get(j);
                if (item.isBlank()) {
                    continue;
                }
                if (indentOf(item) <= indent && !item.strip().startsWith("-")) {
                    break;
                }
                if (!item.strip().startsWith("-")) {
                    break;
                }
                ports.add(unquote(item.strip().substring(1).strip()));
            }
        }
        return ports;
    }

    private static String flociImageProperty() {
        Matcher m = Pattern.compile("<floci\\.image>\\s*([^<\\s]+)\\s*</floci\\.image>")
                .matcher(read(PARENT_POM));
        assertTrue(m.find(), "parent pom.xml must pin floci.image");
        return m.group(1);
    }

    private static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }

    /** The {@code ## Run locally} section of the README, up to the next level-2 heading. */
    private static String runLocallySection() {
        List<String> readme = lines(README);
        StringBuilder section = new StringBuilder();
        boolean in = false;
        for (String line : readme) {
            if (line.matches("^##\\s+Run locally\\s*$")) {
                in = true;
                continue;
            }
            if (in && line.matches("^##\\s.*")) {
                break;
            }
            if (in) {
                section.append(line).append('\n');
            }
        }
        assertTrue(in, "README.md must have a '## Run locally' section");
        return section.toString();
    }

    // ---------------------------------------------------------------- criterion 1: compose, ports, deploy, dummy keys

    @Test
    void composeStartsFlociAndTrino() {
        assertFalse(serviceBlock("floci").isEmpty(), "service floci");
        assertFalse(serviceBlock("trino").isEmpty(), "service trino");
    }

    @Test
    void flociImageIsTheFlociImagePropertyOfTheParentPom() {
        String pinned = flociImageProperty();
        String raw = rawImage("floci");
        if (raw.startsWith("${")) {
            // Passed in by the demo from the pom: the demo must read floci.image, and any default must match it.
            assertTrue(
                    withCalledScripts(DEMO).contains("floci.image"),
                    "floci image comes from a variable (" + raw + "), so demo.sh must read floci.image from the pom");
            if (raw.contains(":-")) {
                assertEquals(pinned, image("floci"), "default of the floci image variable must equal floci.image");
            }
        } else {
            assertEquals(pinned, raw, "floci image must equal floci.image of the parent pom");
        }
    }

    @Test
    void trinoImageIsPinnedNotLatest() {
        String image = image("trino");
        assertFalse(image.contains("${"), "trino image must be a literal pin: " + image);
        boolean digest = image.contains("@sha256:");
        int colon = image.lastIndexOf(':');
        boolean tagged = colon > image.lastIndexOf('/') && colon < image.length() - 1;
        assertTrue(digest || tagged, "trino image needs a tag or a digest: " + image);
        assertFalse(lower(image).endsWith(":latest"), "trino image must not be latest: " + image);
    }

    @Test
    void everyPublishedPortIsBoundToLoopbackOnly() {
        List<String> ports = publishedPorts();
        assertTrue(ports.size() >= 2, "floci and trino must publish at least one port each; found " + ports);
        for (String port : ports) {
            assertTrue(port.startsWith("127.0.0.1:"), "port must be bound to 127.0.0.1: " + port);
        }
        assertFalse(read(COMPOSE).matches("(?s).*network_mode:\\s*\"?host.*"), "no host networking");
    }

    @Test
    void demoDeploysLakehouseStackToFlociWithEmrFalse() {
        String demo = withCalledScripts(DEMO);
        assertTrue(demo.contains("docker compose"), "demo.sh must start the compose file with `docker compose`");
        assertTrue(demo.contains("cdk deploy"), "demo must run cdk deploy");
        assertTrue(demo.matches("(?s).*cdk deploy[^\\n]*\\bLakehouse\\b.*"), "demo must deploy the Lakehouse stack");
        assertTrue(demo.matches("(?s).*-c\\s+\"?emr=false.*"), "demo must deploy with -c emr=false");
    }

    @Test
    void everyLocalScriptSourcesFlociEnvBeforeAnyAwsOrCdkCommand() {
        for (Path script : List.of(DEMO, DOWN, TRINO_QUERIES)) {
            List<String> code = codeLines(script);
            int firstAws = -1;
            int firstSource = -1;
            for (int i = 0; i < code.size(); i++) {
                if (firstSource < 0 && ENV_SOURCE.matcher(code.get(i)).find()) {
                    firstSource = i;
                }
                if (firstAws < 0 && AWS_OR_CDK_COMMAND.matcher(code.get(i)).find()) {
                    firstAws = i;
                }
            }
            if (firstAws >= 0) {
                assertTrue(
                        firstSource >= 0 && firstSource < firstAws,
                        script.getFileName() + " runs aws/cdk before sourcing scripts/floci/env.sh (line '"
                                + code.get(firstAws).strip() + "')");
            }
        }
        assertTrue(
                codeLines(DEMO).stream().anyMatch(l -> ENV_SOURCE.matcher(l).find()),
                "demo.sh must source scripts/floci/env.sh");
    }

    @Test
    void flociEnvUsesDummyKeysAndReplacesAwsConfigAndCredentialsFiles() {
        String env = String.join("\n", codeLines(FLOCI_ENV));
        assertTrue(env.contains("AWS_ACCESS_KEY_ID=test"), "dummy access key");
        assertTrue(env.contains("AWS_SECRET_ACCESS_KEY=test"), "dummy secret key");
        assertTrue(env.matches("(?s).*AWS_CONFIG_FILE=\\S+.*"), "AWS config file replaced");
        assertTrue(env.matches("(?s).*AWS_SHARED_CREDENTIALS_FILE=\\S+.*"), "AWS credentials file replaced");
        assertTrue(env.matches("(?s).*unset[^\\n]*\\bAWS_PROFILE\\b.*"), "AWS_PROFILE unset");
        assertTrue(env.matches("(?s).*AWS_ENDPOINT_URL=http://(localhost|127\\.0\\.0\\.1):\\d+.*"), "local endpoint");
    }

    @Test
    void localScriptsAreExecutableBashWithStrictMode() {
        for (Path script : List.of(DEMO, DOWN, TRINO_QUERIES)) {
            List<String> all = lines(script);
            assertTrue(Files.isExecutable(script), script.getFileName() + " must be executable");
            assertTrue(
                    !all.isEmpty() && all.get(0).matches("^#!\\s*/(usr/)?bin/(env\\s+)?bash.*"),
                    script.getFileName() + " must start with a bash shebang");
            assertTrue(
                    all.stream()
                            .map(String::strip)
                            .anyMatch(l -> l.matches("set\\s+-[A-Za-z]*o\\s+pipefail.*")
                                    && l.split("\\s+")[1].contains("e")
                                    && l.split("\\s+")[1].contains("u")),
                    script.getFileName() + " must `set -euo pipefail` so a failed step fails the demo");
        }
    }

    // ---------------------------------------------------------------- criterion 2: the 25-hour day, idempotent re-run

    @Test
    void demoRunsTheDstDayAndChecksItsRowCounts() {
        String demo = withCalledScripts(DEMO) + withCalledScripts(TRINO_QUERIES);
        assertTrue(demo.contains("2026-10-25"), "demo must run the 25-hour DST day 2026-10-25");
        assertTrue(demo.contains("ree_demand"), "demo must count silver.ree_demand");
        assertTrue(demo.contains("fact_demand_hourly"), "demo must count gold.fact_demand_hourly");
        assertTrue(demo.contains("hours_in_day"), "demo must check dim_date.hours_in_day");
        // Anchored to the expected-values line of demo.sh itself (a bare 25 or 100 matches any other number).
        assertTrue(
                codeLines(DEMO).stream()
                        .anyMatch(l -> l.contains("EXP_SILVER=1200")
                                && l.contains("EXP_GOLD=100")
                                && l.contains("EXP_HOURS=25")),
                "demo.sh must expect silver 1200, gold 100 and hours_in_day 25 for 2026-10-25");
    }

    @Test
    void demoKeepsContainersSoASecondRunReusesThem() {
        String demo = withCalledScripts(DEMO);
        assertFalse(demo.matches("(?s).*docker compose[^\\n]*\\bdown\\b.*"), "demo.sh must not tear the stack down");
        assertFalse(demo.matches("(?s).*docker volume rm.*"), "demo.sh must not remove volumes");
    }

    // ---------------------------------------------------------------- criterion 3: AEMET optional

    @Test
    void demoStoresAemetKeyInFlociSsmOnlyWhenSet() {
        String demo = withCalledScripts(DEMO);
        assertTrue(demo.contains("AEMET_API_KEY"), "demo must read AEMET_API_KEY");
        assertTrue(demo.contains("ssm put-parameter"), "demo must store the key in Floci's SSM");
        assertTrue(demo.contains("/spain-energy-lakehouse/aemet-api-key"), "default parameter name of #35");
        assertTrue(demo.contains("SecureString"), "the key is a SecureString");
        assertFalse(
                demo.matches("(?s).*echo[^\\n]*\\$\\{?AEMET_API_KEY\\b.*"), "the demo must never print the AEMET key");
    }

    @Test
    void demoReportsAemetSkippedWithoutKey() {
        String demo = lower(withCalledScripts(DEMO));
        assertTrue(demo.contains("skipped"), "the report must say that AEMET was skipped when there is no key");
        assertTrue(demo.contains("aemet"), "the skipped line names AEMET");
    }

    @Test
    void demoRunsTheFullStepFunctionsPipelineWhenKeyIsSet() {
        String demo = withCalledScripts(DEMO);
        assertTrue(demo.contains("stepfunctions start-execution"), "full pipeline runs through Step Functions");
    }

    // ---------------------------------------------------------------- criterion 4: Trino on Floci, Athena files

    @Test
    void trinoIcebergCatalogIsGlueOnFloci() throws IOException {
        Properties p = new Properties();
        try (var in = Files.newBufferedReader(ICEBERG_CATALOG)) {
            p.load(in);
        }
        assertEquals("iceberg", p.getProperty("connector.name"), "connector.name");
        assertEquals("glue", p.getProperty("iceberg.catalog.type"), "iceberg.catalog.type");
        Map<String, String> endpoints = new LinkedHashMap<>();
        for (String k : p.stringPropertyNames()) {
            if (lower(k).contains("endpoint")) {
                endpoints.put(k, p.getProperty(k));
            }
        }
        assertTrue(
                endpoints.entrySet().stream()
                        .anyMatch(e -> lower(e.getKey()).contains("glue") && pointsToFloci(e.getValue())),
                "Glue endpoint must point to Floci: " + endpoints);
        assertTrue(
                endpoints.entrySet().stream()
                        .anyMatch(e -> lower(e.getKey()).startsWith("s3.") && pointsToFloci(e.getValue())),
                "S3 endpoint must point to Floci: " + endpoints);
        for (String k : p.stringPropertyNames()) {
            assertFalse(lower(p.getProperty(k)).contains("amazonaws.com"), k + " must not point to real AWS");
            if (lower(k).contains("access-key") || lower(k).contains("secret-key")) {
                assertEquals("test", p.getProperty(k), k + " must be the dummy key");
            }
        }
    }

    private static boolean pointsToFloci(String url) {
        return url != null && url.matches("https?://(floci|localhost|127\\.0\\.0\\.1)(:\\d+)?/?");
    }

    @Test
    void composeMountsTheTrinoCatalogFolder() {
        String trino = String.join("\n", serviceBlock("trino"));
        assertTrue(trino.contains("docker/trino/catalog"), "trino must mount docker/trino/catalog");
    }

    @Test
    void trinoQueriesRunEveryAthenaFileFromTheFolder() {
        String script = withCalledScripts(TRINO_QUERIES);
        assertTrue(
                script.contains("infra/src/main/resources/athena"),
                "trino-queries.sh must read the Athena folder itself (no copied SQL)");
        assertTrue(script.contains("*.sql"), "it must run every .sql file of the folder, not a fixed list");
        assertTrue(script.contains("trino"), "it must run the queries in Trino");
    }

    @Test
    void trinoQueriesWriteTheReportWithOkOrFailed() {
        String script = withCalledScripts(TRINO_QUERIES) + withCalledScripts(DEMO);
        assertTrue(script.contains("target/local-demo/report.md"), "report at target/local-demo/report.md");
        assertTrue(script.matches("(?s).*\\bOK\\b.*"), "report marks a query OK");
        assertTrue(script.matches("(?s).*\\bFAILED\\b.*"), "report marks a query FAILED with Trino's error");
    }

    @Test
    void trinoQueriesCheckTheDstRowsOfTheProfileAndOffsetQueries() {
        String script = withCalledScripts(TRINO_QUERIES) + withCalledScripts(DEMO);
        assertTrue(script.contains("daily_profile"), "daily_profile must be checked");
        assertTrue(script.contains("timestamp_offset_check"), "timestamp_offset_check must be checked");
        assertTrue(script.contains("demand_hourly_wide"), "the view gold.demand_hourly_wide must be checked");
        assertTrue(
                read(TRINO_QUERIES).contains("\"25 rows, hour 2 offsets [120 60]\""),
                "trino-queries.sh must require 25 rows and hour 2 at offsets 120 then 60, in that order");
    }

    @Test
    void demoExitsNonZeroOnAWrongCount() {
        // The count comparison sets a flag that leads to `exit 1` (not any `exit 1`, e.g. lib.sh's pom check).
        String demo = String.join("\n", codeLines(DEMO));
        assertTrue(
                demo.matches("(?s).*\"\\$SILVER\" != \"\\$EXP_SILVER\".*COUNTS_OK=false.*"),
                "demo.sh must compare the silver count with the expected one and flag a mismatch");
        assertTrue(
                demo.matches("(?s).*\\[ \"\\$COUNTS_OK\" = false ][^\\n]*\\n[^\\n]*\\n\\s*exit 1.*"),
                "a wrong count must make demo.sh `exit 1`");
    }

    @Test
    void anyFailedQueryFailsTheDemo() {
        // Decided at checkpoint 2 of #40: every saved query runs on Trino today, so any FAILED one is a regression.
        String script = String.join("\n", codeLines(TRINO_QUERIES));
        assertTrue(
                script.matches("(?s).*FAILED: .*FAILED_QUERIES=\\$\\(\\(FAILED_QUERIES \\+ 1\\)\\).*"),
                "a FAILED query must be counted");
        assertTrue(
                script.matches("(?s).*\\[ \"\\$FAILED_QUERIES\" -ne 0 ][^\\n]*\\n[^\\n]*\\n\\s*exit 1.*"),
                "a FAILED query must make trino-queries.sh `exit 1`");
    }

    // ---------------------------------------------------------------- consistency of the safety settings

    private static String composeEnv(String key) {
        for (String line : serviceBlock("floci")) {
            String t = line.strip();
            if (t.startsWith(key + ":")) {
                return unquote(t.substring(key.length() + 1).strip());
            }
        }
        fail("floci has no environment variable " + key);
        return "";
    }

    @Test
    void downFiltersOnTheNamespaceFlociIsGiven() {
        String namespace = composeEnv("FLOCI_DOCKER_RESOURCE_NAMESPACE");
        assertTrue(
                read(DOWN).contains("FILTER=label=floci_namespace=" + namespace + "\n"),
                "down.sh must filter on the label floci_namespace=" + namespace + " set in docker-compose.yml");
    }

    @Test
    void flociStartsItsContainersOnTheComposeNetwork() {
        String network = composeEnv("FLOCI_SERVICES_DOCKER_NETWORK");
        assertTrue(
                read(COMPOSE)
                        .matches("(?s).*\\nnetworks:\\n  lakehouse:\\n    name: " + Pattern.quote(network) + "\\n.*"),
                "FLOCI_SERVICES_DOCKER_NETWORK must be the name of the compose network");
    }

    @Test
    void downRemovesOnlyWhatCarriesTheDemoLabel() {
        List<String> code = codeLines(DOWN);
        for (String line : code) {
            assertFalse(line.contains("prune"), "down.sh must not prune: " + line);
            if (line.matches(".*docker (ps|volume ls)\\b.*")) {
                assertTrue(line.contains("--filter \"$FILTER\""), "every listing must use the demo label: " + line);
            }
        }
        assertTrue(
                code.stream().anyMatch(l -> l.contains("docker rm -f $IDS")),
                "containers removed from the filtered list");
        assertTrue(
                code.stream().anyMatch(l -> l.contains("docker volume rm $VOLS")),
                "volumes removed from the filtered list");
        assertTrue(
                code.stream().anyMatch(l -> l.matches("IDS=\\$\\(docker ps -aq --filter \"\\$FILTER\"\\)")),
                "IDS comes from the labelled containers only");
        assertTrue(
                code.stream().anyMatch(l -> l.matches("VOLS=\\$\\(docker volume ls -q --filter \"\\$FILTER\"\\)")),
                "VOLS comes from the labelled volumes only");
    }

    @Test
    void downStopsFlociBeforeRemovingItsContainers() {
        List<String> code = codeLines(DOWN);
        int stop = -1;
        int rm = -1;
        for (int i = 0; i < code.size(); i++) {
            if (stop < 0 && code.get(i).matches(".*docker compose .*\\bstop floci\\b.*")) {
                stop = i;
            }
            if (rm < 0 && code.get(i).contains("docker rm -f $IDS")) {
                rm = i;
            }
        }
        assertTrue(stop >= 0 && stop < rm, "down.sh must stop Floci before removing the containers it started");
    }

    @Test
    void demoChecksTheDateFormatBeforeStarting() {
        List<String> code = codeLines(DEMO);
        int check = -1;
        int compose = -1;
        for (int i = 0; i < code.size(); i++) {
            if (check < 0 && code.get(i).contains("[[ $DATE =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]]")) {
                check = i;
            }
            if (compose < 0 && code.get(i).contains("docker compose")) {
                compose = i;
            }
        }
        assertTrue(check >= 0 && check < compose, "demo.sh must check YYYY-MM-DD before starting the stack");
    }

    @Test
    void bothServicesDeclareAHealthcheck() {
        for (String service : List.of("floci", "trino")) {
            assertTrue(
                    serviceBlock(service).stream().anyMatch(l -> l.strip().equals("healthcheck:")),
                    service + " must declare its healthcheck (up --wait and depends_on rely on it)");
        }
    }

    @Test
    void demoStopsWhenTheSpikeFlociHoldsThePort() {
        String demo = String.join("\n", codeLines(DEMO));
        assertTrue(demo.contains("docker ps -q --filter name=^floci$"), "demo.sh must detect the #38 floci container");
        assertFalse(
                demo.matches("(?s).*\\n\\s*docker rm -f floci\\b.*"),
                "demo.sh must not remove a container it did not start");
    }

    @Test
    void demoWaitsForHealthyContainers() {
        assertTrue(
                codeLines(DEMO).stream().anyMatch(l -> l.matches(".*docker compose .*\\bup\\b.*--wait.*")),
                "demo.sh must start the stack with `docker compose ... up -d --wait`");
    }

    // ---------------------------------------------------------------- criterion 5: cleanup

    @Test
    void downRemovesComposeContainersAndVolumes() {
        String down = withCalledScripts(DOWN);
        assertTrue(
                down.matches("(?s).*docker compose[^\\n]*\\bdown\\b[^\\n]*(\\s-v\\b|--volumes).*"),
                "down.sh must run `docker compose ... down -v`");
    }

    @Test
    void downRemovesContainersStartedByFloci() {
        String down = withCalledScripts(DOWN);
        assertTrue(
                down.contains("docker rm") || down.contains("docker container rm"),
                "down.sh must remove the Lambda and DuckDB containers Floci started (not in the compose file)");
    }

    // ---------------------------------------------------------------- criterion 6: README and docs

    @Test
    void readmeRunLocallyExplainsPrerequisites() {
        String s = lower(runLocallySection());
        for (String tool : List.of("docker", "java", "maven", "cdk")) {
            assertTrue(s.contains(tool), "Run locally must list the prerequisite " + tool);
        }
    }

    @Test
    void readmeRunLocallyShowsTheTwoCommands() {
        String s = runLocallySection();
        assertTrue(s.contains("scripts/local/demo.sh"), "Run locally must show scripts/local/demo.sh");
        assertTrue(s.contains("scripts/local/down.sh"), "Run locally must show scripts/local/down.sh");
    }

    @Test
    void readmeRunLocallySaysWhatStillNeedsAws() {
        String s = lower(runLocallySection());
        assertTrue(s.contains("emr serverless"), "EMR Serverless");
        assertTrue(s.contains("bedrock"), "Bedrock");
        assertTrue(s.contains("insights"), "insights");
        assertTrue(s.contains("iam"), "IAM enforcement");
        assertTrue(s.contains("budget"), "the budget");
        assertTrue(s.contains("athena"), "real Athena");
        assertTrue(s.contains("floci") && s.contains("trino"), "what is emulated: Floci and Trino");
    }

    @Test
    void localEmulationDocLinksToRunLocally() {
        assertTrue(
                read(LOCAL_EMULATION).contains("README.md#run-locally"),
                "docs/local-emulation.md must link to README.md#run-locally");
    }
}
