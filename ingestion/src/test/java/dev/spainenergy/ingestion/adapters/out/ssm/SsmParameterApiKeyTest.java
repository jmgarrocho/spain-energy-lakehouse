package dev.spainenergy.ingestion.adapters.out.ssm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;

/** Story #4, criterion 5: the AEMET key comes from an SSM SecureString, read lazily, decrypted and cached. */
class SsmParameterApiKeyTest {

    private static final String PARAMETER = "/spain-energy/aemet/api-key";
    private static final String KEY = "eyJhbGciOiJIUzI1NiJ9.test-key";

    private final FakeSsmClient ssm = new FakeSsmClient().withSecureString(PARAMETER, KEY);

    @Test
    void doesNotCallSsmUntilTheKeyIsNeeded() {
        new SsmParameterApiKey(ssm, PARAMETER);

        assertTrue(ssm.getParameterRequests().isEmpty());
    }

    @Test
    void readsTheNamedSecureStringWithDecryption() {
        String value = new SsmParameterApiKey(ssm, PARAMETER).get();

        assertEquals(KEY, value);
        assertEquals(1, ssm.getParameterRequests().size());
        GetParameterRequest request = ssm.getParameterRequests().get(0);
        assertEquals(PARAMETER, request.name());
        assertEquals(Boolean.TRUE, request.withDecryption());
    }

    @Test
    void cachesTheKeyAfterTheFirstCall() {
        SsmParameterApiKey apiKey = new SsmParameterApiKey(ssm, PARAMETER);

        assertEquals(KEY, apiKey.get());
        assertEquals(KEY, apiKey.get());
        assertEquals(KEY, apiKey.get());

        assertEquals(1, ssm.getParameterRequests().size());
    }

    @Test
    void blankParameterFailsAndIsReadAgainNextTime() {
        FakeSsmClient blank = new FakeSsmClient().withSecureString(PARAMETER, "  ");
        SsmParameterApiKey apiKey = new SsmParameterApiKey(blank, PARAMETER);

        IllegalStateException e = assertThrows(IllegalStateException.class, apiKey::get);
        assertTrue(e.getMessage().contains(PARAMETER), e.getMessage());
        assertThrows(IllegalStateException.class, apiKey::get);

        assertEquals(2, blank.getParameterRequests().size(), "a failed read is not cached");
    }
}
