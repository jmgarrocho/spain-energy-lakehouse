package dev.spainenergy.ingestion.adapters.out.ssm;

import java.util.Objects;
import java.util.function.Supplier;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;

/**
 * An API key kept as an SSM Parameter Store {@code SecureString}, read with decryption on first use and cached for
 * the life of the Lambda container. Standard parameters and standard throughput have no charge.
 * https://docs.aws.amazon.com/systems-manager/latest/userguide/parameter-store-advanced-parameters.html
 */
public final class SsmParameterApiKey implements Supplier<String> {

    private final SsmClient ssm;
    private final String parameterName;
    private volatile String value;

    public SsmParameterApiKey(SsmClient ssm, String parameterName) {
        this.ssm = Objects.requireNonNull(ssm, "ssm");
        if (parameterName == null || parameterName.isBlank()) {
            throw new IllegalArgumentException("parameterName is required");
        }
        this.parameterName = parameterName;
    }

    @Override
    public String get() {
        String cached = value;
        if (cached == null) {
            synchronized (this) {
                cached = value;
                if (cached == null) {
                    cached = read();
                    value = cached;
                }
            }
        }
        return cached;
    }

    private String read() {
        String read = ssm.getParameter(GetParameterRequest.builder()
                        .name(parameterName)
                        .withDecryption(true)
                        .build())
                .parameter()
                .value();
        if (read == null || read.isBlank()) {
            throw new IllegalStateException("SSM parameter " + parameterName + " is empty");
        }
        return read.strip();
    }
}
