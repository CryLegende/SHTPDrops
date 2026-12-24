package org.Cry_Legende.sHTPDrops;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PilesNormalesTest {

    @Test
    void unePileNormaleResteEntiere() {
        assertArrayEquals(new int[]{12}, PilesNormales.decouper(12, 64));
        assertArrayEquals(new int[]{64}, PilesNormales.decouper(64, 64));
    }

    @Test
    void leButinDUneGrossePileEstDecoupeSansRienPerdre() {
        int[] piles = PilesNormales.decouper(300, 64);
        assertArrayEquals(new int[]{64, 64, 64, 64, 44}, piles);
        assertEquals(300, Arrays.stream(piles).sum());
        assertTrue(Arrays.stream(piles).allMatch(n -> n <= 99), "le jeu n'enregistre pas plus de 99 objets dans une pile au sol");
    }

    @Test
    void objetsQuiNeSEmpilentPas() {
        assertArrayEquals(new int[]{1, 1, 1}, PilesNormales.decouper(3, 1));
        assertArrayEquals(new int[]{1, 1}, PilesNormales.decouper(2, 0));
    }

    @Test
    void rienADecouper() {
        assertEquals(0, PilesNormales.decouper(0, 64).length);
        assertEquals(0, PilesNormales.decouper(-5, 64).length);
    }
}
