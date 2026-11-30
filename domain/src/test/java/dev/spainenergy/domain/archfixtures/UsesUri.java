package dev.spainenergy.domain.archfixtures;

import java.net.URI;

/** Deliberately violating class for DomainArchitectureTest: depends on java.net. Test sources only. */
public class UsesUri {
    public URI endpoint() {
        return URI.create("https://example.org");
    }
}
