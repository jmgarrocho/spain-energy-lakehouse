package dev.spainenergy.infra;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Story #42: the local demo gets an Ollama service for the insights summary. Like {@link LocalDemoFilesTest}, the
 * compose file is checked as plain text (no Docker, no YAML library): the image is pinned, the port is bound to
 * 127.0.0.1 only and the pulled models live in a named volume so a second run does not download them again.
 *
 * <p>Paths are relative to the repo root, the parent of the {@code infra} working directory.
 */
class LocalOllamaFilesTest {

    private static final Path COMPOSE = Path.of("..").resolve("docker-compose.yml");
    private static final String SERVICE = "ollama";

    // ---------------------------------------------------------------- helpers

    private static List<String> lines() {
        if (!Files.isRegularFile(COMPOSE)) {
            fail("missing file " + COMPOSE.normalize());
        }
        try {
            return Files.readAllLines(COMPOSE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static int indentOf(String line) {
        int n = 0;
        while (n < line.length() && line.charAt(n) == ' ') {
            n++;
        }
        return n;
    }

    private static String unquote(String s) {
        if (s.length() >= 2 && (s.startsWith("\"") && s.endsWith("\"") || s.startsWith("'") && s.endsWith("'"))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    /** The lines under a key, by indentation: {@code indent} is the key's own indentation (or -1 for any). */
    private static List<String> block(List<String> source, String key, int indent) {
        Pattern p = Pattern.compile("^(\\s*)" + Pattern.quote(key) + ":\\s*$");
        for (int i = 0; i < source.size(); i++) {
            Matcher m = p.matcher(source.get(i));
            if (m.matches() && (indent < 0 || m.group(1).length() == indent)) {
                int own = m.group(1).length();
                List<String> lines = new ArrayList<>();
                for (int j = i + 1; j < source.size(); j++) {
                    String line = source.get(j);
                    if (!line.isBlank() && !line.strip().startsWith("#") && indentOf(line) <= own) {
                        break;
                    }
                    lines.add(line);
                }
                return lines;
            }
        }
        return null;
    }

    private static List<String> serviceBlock() {
        List<String> services = block(lines(), "services", 0);
        assertTrue(services != null, "docker-compose.yml has no services");
        List<String> ollama = block(services, SERVICE, -1);
        if (ollama == null) {
            fail("docker-compose.yml has no service '" + SERVICE + "'");
        }
        return ollama;
    }

    /** Short-syntax list items under a key of the service ({@code ports:}, {@code volumes:}). */
    private static List<String> items(String key) {
        List<String> under = block(serviceBlock(), key, -1);
        List<String> items = new ArrayList<>();
        if (under == null) {
            return items;
        }
        for (String line : under) {
            String t = line.strip();
            if (t.startsWith("-")) {
                items.add(unquote(t.substring(1).strip()));
            }
        }
        return items;
    }

    // ---------------------------------------------------------------- the ollama service

    @Test
    void composeHasAnOllamaService() {
        assertFalse(serviceBlock().isEmpty(), "service ollama");
    }

    @Test
    void ollamaImageIsPinnedNotLatest() {
        String image = null;
        for (String line : serviceBlock()) {
            String t = line.strip();
            if (t.startsWith("image:")) {
                image = unquote(t.substring("image:".length()).strip());
            }
        }
        assertTrue(image != null, "service ollama has no image");
        assertFalse(image.contains("${"), "ollama image must be a literal pin: " + image);
        boolean digest = image.contains("@sha256:");
        int colon = image.lastIndexOf(':');
        boolean tagged = colon > image.lastIndexOf('/') && colon < image.length() - 1;
        assertTrue(digest || tagged, "ollama image needs a tag or a digest: " + image);
        assertFalse(image.toLowerCase(Locale.ROOT).endsWith(":latest"), "ollama image must not be latest: " + image);
    }

    @Test
    void ollamaPortIsBoundToLoopbackOnly() {
        List<String> ports = items("ports");
        assertFalse(ports.isEmpty(), "ollama must publish its API port");
        for (String port : ports) {
            assertTrue(port.startsWith("127.0.0.1:"), "port must be bound to 127.0.0.1: " + port);
        }
    }

    @Test
    void ollamaModelsLiveInANamedVolume() {
        List<String> topLevelVolumes = block(lines(), "volumes", 0);
        assertTrue(topLevelVolumes != null, "docker-compose.yml declares no top-level volumes");
        List<String> declared = new ArrayList<>();
        for (String line : topLevelVolumes) {
            Matcher m = Pattern.compile("^\\s+([\\w.-]+):").matcher(line);
            if (m.find() && indentOf(line) > 0) {
                declared.add(m.group(1));
            }
        }

        boolean named = false;
        for (String volume : items("volumes")) {
            String source = volume.split(":", 2)[0];
            boolean bindMount = source.startsWith(".") || source.startsWith("/") || source.startsWith("~");
            if (!bindMount && declared.contains(source)) {
                named = true;
            }
        }
        assertTrue(named, "ollama needs a named volume declared under top-level volumes; found " + items("volumes"));
    }
}
