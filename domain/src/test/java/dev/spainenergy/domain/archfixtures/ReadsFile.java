package dev.spainenergy.domain.archfixtures;

import java.io.FileInputStream;
import java.io.IOException;

/** Deliberately violating class for DomainArchitectureTest: file I/O in java.io. Test sources only. */
public class ReadsFile {
    public int firstByte(String path) throws IOException {
        try (FileInputStream in = new FileInputStream(path)) {
            return in.read();
        }
    }
}
