package dev.spainenergy.insights.adapters.out.s3;

import dev.spainenergy.insights.ports.SummaryStore;
import java.util.Objects;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/** Writes a summary as one S3 object; S3 replaces an object written to the same key. */
public final class S3SummaryStore implements SummaryStore {

    private final S3Client s3;
    private final String bucket;

    public S3SummaryStore(S3Client s3, String bucket) {
        this.s3 = Objects.requireNonNull(s3, "s3");
        this.bucket = Objects.requireNonNull(bucket, "bucket");
    }

    @Override
    public void put(String key, byte[] json) {
        s3.putObject(
                PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .contentType("application/json")
                        .build(),
                RequestBody.fromBytes(json));
    }
}
