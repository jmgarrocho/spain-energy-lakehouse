package dev.spainenergy.sparkjobs;

/** A day cannot go to silver because bronze does not have every expected dataset for it. */
public class IncompleteBronzeDayException extends RuntimeException {

    public IncompleteBronzeDayException(String message) {
        super(message);
    }
}
