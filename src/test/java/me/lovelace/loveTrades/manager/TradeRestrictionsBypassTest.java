package me.lovelace.loveTrades.manager;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class TradeRestrictionsBypassTest {
    @Test
    void pairCooldownBlocksWithoutBypass() {
        assertEquals(180L, TradeRestrictions.remainingSeconds(180, 1_000L, 1_000L, false));
    }

    @Test
    void bypassLiftsPairCooldown() {
        assertEquals(0L, TradeRestrictions.remainingSeconds(180, 1_000L, 1_000L, true));
    }

    @Test
    void neverTradedOrExpiredOrDisabledIsZero() {
        assertEquals(0L, TradeRestrictions.remainingSeconds(180, null, 1_000L, false));
        assertEquals(0L, TradeRestrictions.remainingSeconds(180, 0L, 1_000_000L, false));
        assertEquals(0L, TradeRestrictions.remainingSeconds(0, 1_000L, 1_000L, false));
    }

    @Test
    void stackLimitIsLiftedByBypassOnly() {
        assertEquals(10, TradeRestrictions.stackLimit(10, false));
        assertEquals(0, TradeRestrictions.stackLimit(10, true));
        assertEquals(0, TradeRestrictions.stackLimit(0, false));
    }
}
