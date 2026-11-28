package dev.spainenergy.ingestion.adapters.out.s3;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

class S3RawStoreTest {

    private static final String BUCKET = "test-lakehouse-bucket";
    private static final String KEY = "bronze/ree/demand-real-time/date=2026-11-27/demand-real-time.json";

    private final FakeS3Client s3 = new FakeS3Client();
    private final S3RawStore store = new S3RawStore(s3, BUCKET);

    @Test
    void putsBytesUnchangedUnderBucketAndKey() {
        byte[] body = "{\"nota\":\"energía · península\"}\n".getBytes(StandardCharsets.UTF_8);

        store.put(KEY, body.clone());

        PutObjectRequest request = s3.putRequests().get(0);
        assertEquals(BUCKET, request.bucket());
        assertEquals(KEY, request.key());
        assertArrayEquals(body, s3.objects().get(BUCKET + "/" + KEY));
    }

    @Test
    void secondPutToSameKeyOverwrites() {
        byte[] first = "{\"v\":1}".getBytes(StandardCharsets.UTF_8);
        byte[] second = "{\"v\":2}".getBytes(StandardCharsets.UTF_8);

        store.put(KEY, first);
        store.put(KEY, second);

        assertEquals(1, s3.objects().size());
        assertArrayEquals(second, s3.objects().get(BUCKET + "/" + KEY));
    }

    @Test
    void writesOneObjectPerPut() {
        store.put(KEY, "{}".getBytes(StandardCharsets.UTF_8));

        assertEquals(1, s3.putRequests().size());
    }
}
