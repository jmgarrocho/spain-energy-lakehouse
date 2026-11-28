package dev.spainenergy.ingestion.ports;

import java.util.Arrays;

/** Raw response body from a source, stored in bronze without changes. */
public record RawResponse(byte[] body) {

    public RawResponse {
        body = body.clone();
    }

    @Override
    public byte[] body() {
        return body.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof RawResponse other && Arrays.equals(body, other.body);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(body);
    }

    @Override
    public String toString() {
        return "RawResponse[" + body.length + " bytes]";
    }
}
