package dev.spainenergy.domain.archfixtures;

import java.io.IOException;
import java.io.Serializable;
import java.io.StringReader;
import java.io.UncheckedIOException;

/**
 * Allowed: java.io types that do no file or network I/O (Serializable, exceptions, in-memory readers).
 * Proves the rule is not so broad that it bans all of java.io. Test sources only.
 */
public class UsesInMemoryJavaIo implements Serializable {
    private static final long serialVersionUID = 1L;

    public int firstChar(String text) {
        try (StringReader reader = new StringReader(text)) {
            return reader.read();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
