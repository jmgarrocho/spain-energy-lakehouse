package dev.spainenergy.ingestion.adapters.out.s3;

import dev.spainenergy.ingestion.ports.RawStore;
import java.util.Objects;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/**
 * Writes bronze objects with a single PutObject. S3 never stores a partial object and a PUT to an existing
 * key replaces it, so re-runs overwrite instead of duplicating.
 * https://docs.aws.amazon.com/AmazonS3/latest/userguide/Welcome.html#ConsistencyModel
 */
public final class S3RawStore implements RawStore {

    private final S3Client s3;
    private final String bucket;

    public S3RawStore(S3Client s3, String bucket) {
        this.s3 = Objects.requireNonNull(s3, "s3");
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalArgumentException("bucket is required");
        }
        this.bucket = bucket;
    }

    @Override
    public void put(String key, byte[] body) {
        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(bucket)
                .key(key)
                .contentType("application/json")
                .build();
        s3.putObject(request, RequestBody.fromBytes(body));
    }
}
