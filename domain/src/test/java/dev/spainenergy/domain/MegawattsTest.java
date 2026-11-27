package dev.spainenergy.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class MegawattsTest {

    @Test
    void addsTwoValues() {
        assertEquals(Megawatts.of(30_500.5), Megawatts.of(30_000).plus(Megawatts.of(500.5)));
    }

    @Test
    void rejectsNegativeValues() {
        assertThrows(IllegalArgumentException.class, () -> Megawatts.of(-1));
    }

    @Test
    void rejectsNonFiniteValues() {
        assertThrows(IllegalArgumentException.class, () -> Megawatts.of(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> Megawatts.of(Double.POSITIVE_INFINITY));
    }

    @Test
    void zeroIsAllowed() {
        assertEquals(0.0, Megawatts.of(0).value());
    }

    @Test
    void comparesByValue() {
        assertTrue(Megawatts.of(100).compareTo(Megawatts.of(200)) < 0);
    }
}
