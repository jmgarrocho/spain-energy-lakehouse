package dev.spainenergy.domain.archfixtures;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Deliberately violating class for DomainArchitectureTest: file I/O through java.nio.file. Test sources only. */
public class UsesNioFiles {
    public String read(String path) throws IOException {
        return Files.readString(Path.of(path));
    }
}
