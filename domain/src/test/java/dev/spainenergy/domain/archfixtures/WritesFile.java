package dev.spainenergy.domain.archfixtures;

import java.io.FileWriter;
import java.io.IOException;

/** Deliberately violating class for DomainArchitectureTest: file I/O in java.io. Test sources only. */
public class WritesFile {
    public void write(String path, String text) throws IOException {
        try (FileWriter out = new FileWriter(path)) {
            out.write(text);
        }
    }
}
