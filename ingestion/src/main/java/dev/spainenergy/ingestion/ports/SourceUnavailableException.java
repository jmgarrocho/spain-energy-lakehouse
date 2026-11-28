package dev.spainenergy.ingestion.ports;

/** The source did not return usable data (non-2xx status, empty body, timeout, I/O error). */
public class SourceUnavailableException extends RuntimeException {

    public SourceUnavailableException(String message) {
        super(message);
    }

    public SourceUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
