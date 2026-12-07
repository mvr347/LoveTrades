package me.lovelace.loveTrades.manager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import me.lovelace.loveTrades.trade.TradeSession;
import org.junit.jupiter.api.Test;

/** Changing an offer must un-ready BOTH players: a confirmation never rides along with a different offer. */
class TradeReadyResetTest {

    private static TradeSession session() {
        return new TradeSession(UUID.randomUUID(), UUID.randomUUID(), null);
    }

    @Test
    void theChangersOwnConfirmationIsDroppedToo() {
        TradeSession s = session();
        s.setReady(true, true);   // left confirmed the offer as it stood
        List<String> dropped = new ArrayList<>();

        TradeManager.dropReady(s, (left, ready) -> dropped.add((left ? "L" : "R") + ready));

        assertFalse(s.isReadyOf(true), "the player who edits must lose their own ready flag");
        assertEquals(List.of("Lfalse"), dropped);
    }

    @Test
    void bothConfirmationsAreDropped() {
        TradeSession s = session();
        s.setReady(true, true);
        s.setReady(false, true);
        List<String> dropped = new ArrayList<>();

        TradeManager.dropReady(s, (left, ready) -> dropped.add((left ? "L" : "R") + ready));

        assertFalse(s.isReadyOf(true));
        assertFalse(s.isReadyOf(false));
        assertFalse(s.bothReady());
        assertEquals(List.of("Lfalse", "Rfalse"), dropped);
    }

    @Test
    void nothingIsReportedWhenNobodyWasReady() {
        TradeSession s = session();
        List<String> dropped = new ArrayList<>();

        TradeManager.dropReady(s, (left, ready) -> dropped.add("x"));

        assertTrue(dropped.isEmpty(), "no status-slot redraw for a side that was not ready");
    }
}
