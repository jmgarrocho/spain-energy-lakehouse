package dev.spainenergy.domain.archfixtures;

import java.net.http.HttpClient;

/** Deliberately violating class for DomainArchitectureTest: network I/O through java.net.http. Test sources only. */
public class UsesHttpClient {
    public HttpClient client() {
        return HttpClient.newHttpClient();
    }
}
