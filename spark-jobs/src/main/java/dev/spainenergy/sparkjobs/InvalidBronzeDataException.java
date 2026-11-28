package dev.spainenergy.sparkjobs;

/** Bronze data failed validation; nothing was written. */
public class InvalidBronzeDataException extends RuntimeException {

    public InvalidBronzeDataException(String message) {
        super(message);
    }

    public InvalidBronzeDataException(String message, Throwable cause) {
        super(message, cause);
    }
}
