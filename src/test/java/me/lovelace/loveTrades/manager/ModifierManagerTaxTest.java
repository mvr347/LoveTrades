package me.lovelace.loveTrades.manager;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ModifierManagerTaxTest {

    @Test
    void negativeTaxNeverMultipliesItems() {
        assertEquals(64, ModifierManager.applyItemTax(64, -10.0));
        assertEquals(64, ModifierManager.applyItemTax(64, -1000.0));
    }

    @Test
    void negativeTaxNeverMultipliesXp() {
        assertEquals(30, ModifierManager.applyXpTax(30, -25.0));
    }

    @Test
    void positiveTaxReducesAndCapsAtHundred() {
        assertEquals(32, ModifierManager.applyItemTax(64, 50.0));
        assertEquals(0, ModifierManager.applyItemTax(64, 150.0));
        assertEquals(0, ModifierManager.applyXpTax(10, 100.0));
    }

    @Test
    void clampRateBounds() {
        assertEquals(0.0, ModifierManager.clampRate(-5));
        assertEquals(100.0, ModifierManager.clampRate(500));
        assertEquals(12.5, ModifierManager.clampRate(12.5));
    }

    @Test
    void politenessSetsTheRateAndOutcastIgnoresDiscounts() {
        double[] scale = ConfigManager.DEFAULT_TAX_BY_POLITENESS;
        assertEquals(75.0, ModifierManager.combine(0, scale, -20.0));
        assertEquals(20.0, ModifierManager.combine(3, scale, 0.0));
        assertEquals(-5.0, ModifierManager.combine(6, scale, -10.0));
        for (int level = 1; level < scale.length; level++) {
            org.junit.jupiter.api.Assertions.assertTrue(scale[level] < scale[level - 1]);
        }
    }

    @Test
    void roundingFavoursTheReceiver() {
        assertEquals(1, ModifierManager.applyItemTax(1, 75.0));
        assertEquals(1, ModifierManager.applyXpTax(1, 5.0));
        assertEquals(4, ModifierManager.applyItemTax(4, 20.0));
        assertEquals(1, ModifierManager.applyItemTax(4, 75.0));
    }

    @Test
    void storedLevelTaxesAreDroppedOnce() {
        var players = new org.bukkit.configuration.file.YamlConfiguration();
        players.set("players.a.tax", 20.0);
        players.set("players.a.requests-enabled", false);
        players.set("players.b.tax", 12.0);
        org.junit.jupiter.api.Assertions.assertTrue(ModifierManager.dropLevelTaxes(players));
        org.junit.jupiter.api.Assertions.assertFalse(players.isSet("players.a.tax"));
        org.junit.jupiter.api.Assertions.assertTrue(players.isSet("players.a.requests-enabled"));
        assertEquals(12.0, players.getDouble("players.b.tax"));
        players.set("players.a.tax", 20.0);
        org.junit.jupiter.api.Assertions.assertFalse(ModifierManager.dropLevelTaxes(players));
        assertEquals(20.0, players.getDouble("players.a.tax"));
    }
}
