package dev.spainenergy.ingestion.adapters.out.s3;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;

/** Hand-written S3 fake: an in-memory bucket map with S3 overwrite semantics. Any other S3 call fails. */
public final class FakeS3Client implements S3Client {

    private final Map<String, byte[]> objects = new LinkedHashMap<>();
    private final List<PutObjectRequest> putRequests = new ArrayList<>();

    @Override
    public PutObjectResponse putObject(PutObjectRequest request, RequestBody requestBody) {
        putRequests.add(request);
        try (InputStream in = requestBody.contentStreamProvider().newStream()) {
            objects.put(request.bucket() + "/" + request.key(), in.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return PutObjectResponse.builder().build();
    }

    /** Objects keyed as {@code bucket/key}. */
    public Map<String, byte[]> objects() {
        return Map.copyOf(objects);
    }

    public List<PutObjectRequest> putRequests() {
        return List.copyOf(putRequests);
    }

    @Override
    public String serviceName() {
        return "s3";
    }

    @Override
    public void close() {}
}
