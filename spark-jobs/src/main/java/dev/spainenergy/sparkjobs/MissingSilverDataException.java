package dev.spainenergy.sparkjobs;

/** Silver has no rows for the requested day, so gold refuses to load it instead of wiping the day. */
public class MissingSilverDataException extends RuntimeException {

    public MissingSilverDataException(String message) {
        super(message);
    }
}
