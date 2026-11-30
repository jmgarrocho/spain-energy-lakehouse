package dev.spainenergy.domain.archfixtures;

import java.io.IOException;
import java.io.RandomAccessFile;

/** Deliberately violating class for DomainArchitectureTest: file I/O in java.io. Test sources only. */
public class UsesRandomAccessFile {
    public long length(String path) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(path, "r")) {
            return file.length();
        }
    }
}
