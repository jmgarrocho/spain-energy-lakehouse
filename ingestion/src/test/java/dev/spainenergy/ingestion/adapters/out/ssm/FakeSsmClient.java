package dev.spainenergy.ingestion.adapters.out.ssm;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;
import software.amazon.awssdk.services.ssm.model.GetParameterResponse;
import software.amazon.awssdk.services.ssm.model.Parameter;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;
import software.amazon.awssdk.services.ssm.model.ParameterType;

/**
 * Hand-written SSM fake: in-memory SecureString parameters. Returns the plain value only when asked to decrypt
 * (otherwise a placeholder, as SSM returns ciphertext). Any other SSM call fails.
 */
public final class FakeSsmClient implements SsmClient {

    private final Map<String, String> secureStrings = new HashMap<>();
    private final List<GetParameterRequest> getParameterRequests = new ArrayList<>();

    public FakeSsmClient withSecureString(String name, String value) {
        secureStrings.put(name, value);
        return this;
    }

    @Override
    public GetParameterResponse getParameter(GetParameterRequest request) {
        getParameterRequests.add(request);
        String value = secureStrings.get(request.name());
        if (value == null) {
            throw ParameterNotFoundException.builder()
                    .message("Parameter " + request.name() + " not found")
                    .build();
        }
        boolean decrypt = Boolean.TRUE.equals(request.withDecryption());
        return GetParameterResponse.builder()
                .parameter(Parameter.builder()
                        .name(request.name())
                        .type(ParameterType.SECURE_STRING)
                        .value(decrypt ? value : "AQICAHencrypted-blob")
                        .build())
                .build();
    }

    public List<GetParameterRequest> getParameterRequests() {
        return List.copyOf(getParameterRequests);
    }

    @Override
    public String serviceName() {
        return "ssm";
    }

    @Override
    public void close() {}
}
