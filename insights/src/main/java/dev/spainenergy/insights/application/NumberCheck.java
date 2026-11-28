package dev.spainenergy.insights.application;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Warns about numbers in the LLM text that are not in the facts it was given. It never fails a run: the summary is
 * stored with the numbers it could not match ({@code unverified_numbers}), so how often the model adds a number can
 * be measured (decided in #12).
 *
 * <p>Numbers are compared by absolute value, so {@code +150 MW} in the facts matches "150 MW" in the text, and
 * {@code 1.0} matches {@code 1}. Commas between groups of three digits are thousands separators ({@code 21,150} is
 * {@code 21150}). The parts of a date ({@code 2025-01-15}) and of a time ({@code 04:00}) are separate numbers, and
 * they are in the facts too. Known limits: numbers written as words ("twenty") are not seen, and a value rewritten in
 * another unit ({@code 21 GW}) is reported even when correct.
 */
public final class NumberCheck {

    /** Digits with optional thousands commas or a decimal part; no sign (compared by absolute value). */
    private static final Pattern NUMBER = Pattern.compile("\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?");

    /**
     * The numbers in {@code text} that do not appear in {@code facts}, as written in the text, in order of first
     * appearance and without repeats. Empty when every number matches.
     */
    public static List<String> unverified(String text, String facts) {
        Set<BigDecimal> known = new HashSet<>();
        for (String token : tokens(facts)) {
            known.add(value(token));
        }
        Set<String> unknown = new LinkedHashSet<>();
        for (String token : tokens(text)) {
            if (!known.contains(value(token))) {
                unknown.add(token);
            }
        }
        return List.copyOf(unknown);
    }

    private static List<String> tokens(String text) {
        List<String> tokens = new ArrayList<>();
        Matcher m = NUMBER.matcher(text);
        while (m.find()) {
            tokens.add(m.group());
        }
        return tokens;
    }

    /** Normalised value: no thousands commas, no trailing zeros, so {@code 1.0}, {@code 1} and {@code 01} match. */
    private static BigDecimal value(String token) {
        BigDecimal value = new BigDecimal(token.replace(",", "")).stripTrailingZeros();
        return value.signum() == 0 ? BigDecimal.ZERO : value;
    }

    private NumberCheck() {}
}
