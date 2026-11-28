package dev.spainenergy.insights.adapters.out.s3;

import static dev.spainenergy.insights.testing.Fixtures.KEY_JAN_15;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

class S3SummaryStoreTest {

    private static final String BUCKET = "test-lake-bucket";

    private final FakeS3Client s3 = new FakeS3Client();
    private final S3SummaryStore store = new S3SummaryStore(s3, BUCKET);

    // Criterion 1: summary.json is written to the lake bucket under the given key.

    @Test
    void putsJsonBytesUnderKeyInLakeBucket() {
        byte[] json = "{\"summary\":\"energía\"}".getBytes(StandardCharsets.UTF_8);

        store.put(KEY_JAN_15, json);

        PutObjectRequest request = s3.putRequests().get(0);
        assertEquals(BUCKET, request.bucket());
        assertEquals(KEY_JAN_15, request.key());
        assertEquals("application/json", request.contentType());
        assertArrayEquals(json, s3.objects().get(BUCKET + "/" + KEY_JAN_15));
    }

    // Criterion 4: a re-run overwrites the same object.

    @Test
    void secondPutToSameKeyOverwrites() {
        store.put(KEY_JAN_15, "{\"v\":1}".getBytes(StandardCharsets.UTF_8));
        store.put(KEY_JAN_15, "{\"v\":2}".getBytes(StandardCharsets.UTF_8));

        assertEquals(1, s3.objects().size());
        assertEquals(2, s3.putRequests().size());
        assertArrayEquals(
                "{\"v\":2}".getBytes(StandardCharsets.UTF_8), s3.objects().get(BUCKET + "/" + KEY_JAN_15));
    }
}
