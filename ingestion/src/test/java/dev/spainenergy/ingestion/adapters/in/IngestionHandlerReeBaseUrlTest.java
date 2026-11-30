package dev.spainenergy.ingestion.adapters.in;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.ingestion.adapters.out.ree.ReeHttpClient;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** No-arg wiring reads the optional REE_BASE_URL; tested through the pure helper, no env mutation. */
class IngestionHandlerReeBaseUrlTest {

    @Test
    void envVarIsNamedReeBaseUrl() {
        assertEquals("REE_BASE_URL", IngestionHandler.REE_BASE_URL_ENV);
    }

    @Test
    void usesReeBaseUrlWhenSet() {
        String value = "http://127.0.0.1:8089/apidatos/es/datos";

        assertEquals(URI.create(value), IngestionHandler.reeBaseUri(value));
    }

    @Test
    void acceptsHttpsReeBaseUrl() {
        String value = "https://stub.example.org/apidatos/es/datos";

        assertEquals(URI.create(value), IngestionHandler.reeBaseUri(value));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   "})
    void defaultBaseUriIsUnchangedWhenReeBaseUrlIsUnsetOrBlank(String value) {
        assertEquals(ReeHttpClient.DEFAULT_BASE_URI, IngestionHandler.reeBaseUri(value));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/apidatos/es/datos",
                "apidatos/es/datos",
                "ftp://host/apidatos",
                "file:///tmp/ree",
                "http://127.0.0.1:8080/apidatos/es/datos?a=b",
                "https://apidatos.ree.es/en/datos#fragment"
            })
    void rejectsNonAbsoluteNonHttpOrQueryOrFragmentReeBaseUrl(String value) {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> IngestionHandler.reeBaseUri(value));

        assertTrue(e.getMessage().contains("REE_BASE_URL"), e.getMessage());
    }
}
