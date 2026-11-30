package dev.spainenergy.domain.archfixtures;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;

/** Deliberately violating class for DomainArchitectureTest: file I/O through java.nio.channels. Test sources only. */
public class UsesFileChannel {
    public long size(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path)) {
            return channel.size();
        }
    }
}
