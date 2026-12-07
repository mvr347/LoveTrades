package me.lovelace.loveTrades.manager;

import me.lovelace.loveTrades.LoveTrades;
import me.lovelace.loveTrades.api.ClanIntegration;
import me.lovelace.loveTrades.api.events.*;
import me.lovelace.loveTrades.gui.TradeInventory;
import me.lovelace.loveTrades.trade.TradeRequest;
import me.lovelace.loveTrades.trade.TradeSession;
import me.lovelace.loveTrades.trade.TradeState;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class TradeManager {

    private final LoveTrades plugin;
    private final ConfigManager config;
    private final ModifierManager modifiers;
    private final TradeRestrictions restrictions;

    private final Map<UUID, TradeSession>   activeSessions    = new ConcurrentHashMap<>();
    private final Map<UUID, TradeRequest>   pendingRequests   = new ConcurrentHashMap<>();

    // UUIDs whose next InventoryCloseEvent should be ignored (programmatic close)
    private final Set<UUID> programmaticCloseSet = new HashSet<>();

    // UUIDs already warned about the stack limit in the current session
    private final Map<UUID, Boolean> stackLimitWarned = new HashMap<>();

    // Set while the plugin is being disabled so item returns happen synchronously
    private boolean disabling = false;

    private BukkitTask inactivityCheckTask;
    private final PendingReturnStore pendingReturns;

    public TradeManager(LoveTrades plugin, ConfigManager config, ModifierManager modifiers) {
        this.plugin       = plugin;
        this.config       = config;
        this.modifiers    = modifiers;
        this.restrictions = new TradeRestrictions(config);
        this.pendingReturns = new PendingReturnStore(plugin);

        this.inactivityCheckTask = Bukkit.getScheduler().runTaskTimer(plugin, this::checkInactiveSessions, 20L, 20L);
    }

    public TradeRestrictions getRestrictions() { return restrictions; }

    // ── Queries ────────────────────────────────────────────────────────────────

    public boolean isInSession(UUID uuid)         { return activeSessions.containsKey(uuid); }
    public boolean hasPendingRequest(UUID uuid)   { return pendingRequests.containsKey(uuid); }
    public TradeSession getSession(UUID uuid)     { return activeSessions.get(uuid); }
    public boolean isProgrammaticClose(UUID uuid) { return programmaticCloseSet.remove(uuid); }

    // ── Request flow ───────────────────────────────────────────────────────────

    public void sendRequest(Player sender, Player target) {
        // Target has disabled incoming trade requests
        if (!modifiers.isRequestsEnabled(target.getUniqueId())) {
            sender.sendMessage(msg("requests-disabled", "{player}", target.getName()));
            return;
        }

        // Clan enemy check
        if (isClanEnemy(sender, target)) {
            sender.sendMessage(msg("clan-enemy-blocked", "", ""));
            return;
        }

        TradeRequestEvent event = new TradeRequestEvent(sender, target);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled()) return;

        TradeRequest request = new TradeRequest(sender.getUniqueId(), target.getUniqueId());
        int timeoutTicks = config.getRequestTimeout() * 20;

        BukkitTask expiry = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (pendingRequests.remove(target.getUniqueId()) != null) {
                sender.sendMessage(msg("request-expired-sender", "{player}", target.getName()));
                target.sendMessage(msg("request-expired", "{player}", sender.getName()));
            }
        }, timeoutTicks);

        request.setExpiryTask(expiry);
        pendingRequests.put(target.getUniqueId(), request);

        sender.sendMessage(msg("request-sent", "{player}", target.getName()));

        // Текст уведомления и подписи кнопок берутся из config.yml: раньше они были захардкожены
        // здесь, из-за чего ключ messages.request-received существовал, но не использовался, и
        // перевести/изменить это сообщение было нельзя.
        Component clickable = msg("request-received", "{player}", sender.getName())
            .append(Component.text(" "))
            .append(legacy(config.getMessage("request-accept-button", "&a&l[Принять]"))
                .clickEvent(ClickEvent.runCommand("/trade accept " + sender.getName())))
            .append(Component.text(" "))
            .append(legacy(config.getMessage("request-deny-button", "&c&l[Отказаться]"))
                .clickEvent(ClickEvent.runCommand("/trade deny " + sender.getName())));
        target.sendMessage(clickable);
    }

    public void acceptRequest(Player receiver, String senderName) {
        Player sender = Bukkit.getPlayerExact(senderName);
        if (sender == null) {
            receiver.sendMessage(msg("player-offline", "{player}", senderName));
            return;
        }
        TradeRequest request = pendingRequests.get(receiver.getUniqueId());
        if (request == null || !request.getSender().equals(sender.getUniqueId())) {
            receiver.sendMessage(msg("no-pending-request", "{player}", senderName));
            return;
        }
        pendingRequests.remove(receiver.getUniqueId());
        request.cancelExpiryTask();

        if (isInSession(sender.getUniqueId())) {
            receiver.sendMessage(msg("already-trading", "{player}", senderName));
            return;
        }
        if (isInSession(receiver.getUniqueId())) {
            receiver.sendMessage(msg("already-trading-self", "{player}", ""));
            return;
        }

        // Перепроверяем бой и кулдаун: с момента отправки запроса игроки могли
        // вступить в схватку, а кулдаун — истечь или, наоборот, начаться.
        if (!passesPreTradeChecks(receiver, sender)) return;

        // Перепроверяем статус клана: враждебность могла наступить уже после отправки
        // запроса (например, объявление войны), пока он ждал принятия — без этой проверки
        // блок торговли с врагом обходился простым таймингом.
        if (isClanEnemy(sender, receiver)) {
            receiver.sendMessage(msg("clan-enemy-blocked", "", ""));
            return;
        }

        startTrade(sender, receiver);
    }

    public void denyRequest(Player receiver, String senderName) {
        Player sender = Bukkit.getPlayerExact(senderName);
        UUID senderUuid = sender != null ? sender.getUniqueId() : null;

        TradeRequest request = pendingRequests.get(receiver.getUniqueId());
        if (request == null || (senderUuid != null && !request.getSender().equals(senderUuid))) {
            receiver.sendMessage(msg("no-pending-request", "{player}", senderName));
            return;
        }
        pendingRequests.remove(receiver.getUniqueId());
        request.cancelExpiryTask();

        receiver.sendMessage(legacy(config.getMessage("request-denied-self", "&cВы отклонили запрос на торговлю.")));
        if (sender != null) {
            sender.sendMessage(legacy(config.getMessage("request-denied-sender", "&c{player} отклонил ваш запрос на торговлю.")
                    .replace("{player}", receiver.getName())));
        }
    }

    // ── Session lifecycle ──────────────────────────────────────────────────────

    private void startTrade(Player left, Player right) {
        Inventory inv = TradeInventory.createInventory(left, right);
        TradeSession session = new TradeSession(left.getUniqueId(), right.getUniqueId(), inv);

        // Determine clan ally bonus at session start
        if (config.isClanEnabled()) {
            ClanIntegration clan = plugin.getClanIntegration();
            if (clan != null && clan.isAlly(left, right)) {
                session.setAllyBonus(true);
                left.sendMessage(msg("clan-ally-bonus", "", ""));
                right.sendMessage(msg("clan-ally-bonus", "", ""));
            }
        }

        activeSessions.put(left.getUniqueId(),  session);
        activeSessions.put(right.getUniqueId(), session);

        int[] table = config.getTradeSlotsByPoliteness();
        int leftCount  = TradeRules.tradeSlots(politenessLevel(left),  table, TradeInventory.LEFT_ITEM_SLOTS.length);
        int rightCount = TradeRules.tradeSlots(politenessLevel(right), table, TradeInventory.RIGHT_ITEM_SLOTS.length);
        session.setSlots(TradeInventory.unlocked(TradeInventory.LEFT_ITEM_SLOTS, leftCount),
                         TradeInventory.unlocked(TradeInventory.RIGHT_ITEM_SLOTS, rightCount));
        TradeInventory.fillLockedSlots(inv, TradeInventory.LEFT_ITEM_SLOTS, leftCount);
        TradeInventory.fillLockedSlots(inv, TradeInventory.RIGHT_ITEM_SLOTS, rightCount);

        TradeInventory.configureXp(config.getMaxXpLevelsPerSide(), config.getXpShiftStep());
        TradeInventory.initLayout(inv, session, left, right, modifiers, config.getClanAllyBonus());

        Bukkit.getPluginManager().callEvent(new TradeStartEvent(left, right, session));

        left.openInventory(inv);
        right.openInventory(inv);
    }

    public void toggleReady(TradeSession session, boolean isLeft, Player player) {
        if (session.getState() != TradeState.ACTIVE) return;

        session.touch();
        boolean nowReady = !session.isReadyOf(isLeft);

        // Подтвердить готовность можно только уложившись в лимит стаков
        if (nowReady && restrictions.exceedsStackLimit(player, session.getInventory(), itemSlotsOf(session, isLeft))) {
            sendStackLimitMessage(player, session, isLeft);
            return;
        }
        session.setReady(isLeft, nowReady);
        TradeInventory.updateStatusSlot(session.getInventory(), isLeft, nowReady);

        if (session.bothReady()) {
            startCountdown(session);
        }
    }

    private void startCountdown(TradeSession session) {
        session.setState(TradeState.COUNTDOWN);
        int duration = config.getCountdownDuration();
        session.setCountdownRemaining(duration);

        TradeInventory.applyCountdownUI(session.getInventory(), duration);
        Bukkit.getPluginManager().callEvent(new TradeCountdownStartEvent(session));

        BukkitTask task = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            int remaining = session.getCountdownRemaining() - 1;
            session.setCountdownRemaining(remaining);

            if (remaining <= 0) {
                BukkitTask self = session.getCountdownTask();
                if (self != null) self.cancel();
                session.setCountdownTask(null);
                completeTrade(session);
            } else {
                TradeInventory.updateTimerDisplay(session.getInventory(), remaining);
            }
        }, 20L, 20L);

        session.setCountdownTask(task);
    }

    public void cancelCountdown(TradeSession session, Player canceller,
                                TradeCountdownCancelEvent.Reason reason) {
        if (session.getState() != TradeState.COUNTDOWN) return;

        BukkitTask task = session.getCountdownTask();
        if (task != null) { task.cancel(); session.setCountdownTask(null); }

        session.setState(TradeState.ACTIVE);
        session.setReady(true,  false);
        session.setReady(false, false);
        session.touch();

        Player left  = Bukkit.getPlayer(session.getPlayerLeft());
        Player right = Bukkit.getPlayer(session.getPlayerRight());

        TradeInventory.restoreNormalLayout(session.getInventory(), session, left, right, modifiers, config.getClanAllyBonus());

        Bukkit.getPluginManager().callEvent(
            new TradeCountdownCancelEvent(session, canceller, reason));
    }

    private void completeTrade(TradeSession session) {
        // The state turns COMPLETED only after every check below has passed: cancelTrade() ignores a COMPLETED session, so
        // marking it first made each failed check a silent no-op that left the window open and both players stuck in the trade.
        Player left  = Bukkit.getPlayer(session.getPlayerLeft());
        Player right = Bukkit.getPlayer(session.getPlayerRight());

        if (left == null || !left.isOnline() || right == null || !right.isOnline()) {
            cancelTrade(session, TradeCancelEvent.Reason.DISCONNECT);
            return;
        }

        // Re-validate committed XP right before transferring it: a player may have spent
        // levels (enchanting, anvil, etc.) after committing them to the trade but before
        // the countdown finished. Transferring the originally-committed amount in that
        // case would create XP out of nothing, so bail out instead.
        if (left.getLevel() < session.getXpLeft() || right.getLevel() < session.getXpRight()) {
            cancelTrade(session, TradeCancelEvent.Reason.INSUFFICIENT_XP);
            return;
        }

        // Re-check clan relationship right before payout too: the pair could have gone to war
        // during the trade/countdown window, not just between request and accept.
        if (isClanEnemy(left, right)) {
            cancelTrade(session, TradeCancelEvent.Reason.CLAN_ENEMY);
            return;
        }

        Inventory inv = session.getInventory();

        // Финальная проверка лимита: предложение могло измениться после подтверждения
        // готовности (например, через drag, не прошедший проверку при клике).
        if (restrictions.exceedsStackLimit(left,  inv, session.getSlotsOf(true))
            || restrictions.exceedsStackLimit(right, inv, session.getSlotsOf(false))) {
            cancelTrade(session, TradeCancelEvent.Reason.STACK_LIMIT);
            return;
        }

        List<ItemStack> leftOffer  = collectSlots(inv, session.getSlotsOf(true));
        List<ItemStack> rightOffer = collectSlots(inv, session.getSlotsOf(false));

        // Clan ally bonus modifier (negative = discount for both receivers)
        double allyMod = session.isAllyBonus() ? config.getClanAllyBonus() : 0.0;

        // leftOffer goes to right (taxed by right's effective tax + ally mod)
        // rightOffer goes to left (taxed by left's effective tax + ally mod)
        double leftTax  = modifiers.getEffectiveTax(left,  allyMod);
        double rightTax = modifiers.getEffectiveTax(right, allyMod);

        // Единый налог LoveCore считается по получателю — тот же принцип, что и rightTax/leftTax
        // выше (получатель платит за свою же ставку, не за чужую).
        List<ItemStack> itemsForRight = applyCoinTax(leftOffer,  applyItemTax(leftOffer,  rightTax), right.getUniqueId());
        List<ItemStack> itemsForLeft  = applyCoinTax(rightOffer, applyItemTax(rightOffer, leftTax),  left.getUniqueId());

        // XP levels: left offers xpLeft to right, right offers xpRight to left
        int xpForRight = modifiers.applyXpTax(session.getXpLeft(),  rightTax);
        int xpForLeft  = modifiers.applyXpTax(session.getXpRight(), leftTax);

        TradePreCompleteEvent preEvent = new TradePreCompleteEvent(
            session, itemsForLeft, itemsForRight, xpForLeft, xpForRight);
        Bukkit.getPluginManager().callEvent(preEvent);

        if (preEvent.isCancelled()) {
            cancelTrade(session, TradeCancelEvent.Reason.PLUGIN_CANCELLED);
            return;
        }

        // Plugins listening to the pre-complete event ran in between: re-check the levels once more right before taking them.
        if (left.getLevel() < session.getXpLeft() || right.getLevel() < session.getXpRight()) {
            cancelTrade(session, TradeCancelEvent.Reason.INSUFFICIENT_XP);
            return;
        }

        session.setState(TradeState.COMPLETED);
        closeInventoriesProgrammatically(session, left, right);

        // Counted before delivery: Inventory#addItem shrinks the very stacks it is handed while merging them
        long leftGave = amount(leftOffer);
        long rightGave = amount(rightOffer);
        long leftGot = amount(preEvent.getItemsForLeft());
        long rightGot = amount(preEvent.getItemsForRight());

        giveItems(left,  preEvent.getItemsForLeft());
        giveItems(right, preEvent.getItemsForRight());

        // XP is stored and transferred in levels
        deductXpLevels(left,  session.getXpLeft());
        deductXpLevels(right, session.getXpRight());
        left.giveExpLevels(preEvent.getXpForLeft());
        right.giveExpLevels(preEvent.getXpForRight());

        restrictions.recordCompletedTrade(session.getPlayerLeft(), session.getPlayerRight());
        recordStats(session, leftGave, rightGave, leftGot, rightGot);
        removeSession(session);

        left.sendMessage(msg("trade-complete", "", ""));
        right.sendMessage(msg("trade-complete", "", ""));
        pointlessButFair(left, right, leftOffer, rightOffer, session);

        Bukkit.getPluginManager().callEvent(new TradeCompleteEvent(session));
        reportTradeToCore(session.getPlayerLeft());
        reportTradeToCore(session.getPlayerRight());
    }

    /** Counts the finished trade for both sides: what each gave, what reached the other, what the tax took. */
    private void recordStats(TradeSession session, long leftGave, long rightGave, long leftGot, long rightGot) {
        plugin.getTradeStats().record(session.getPlayerLeft(), session.getPlayerRight(), leftGave, rightGave, leftGot);
        plugin.getTradeStats().record(session.getPlayerRight(), session.getPlayerLeft(), rightGave, leftGave, rightGot);
    }

    private static long amount(List<ItemStack> stacks) {
        long total = 0;
        for (ItemStack stack : stacks) {
            if (stack != null && !stack.getType().isAir()) total += stack.getAmount();
        }
        return total;
    }

    /** Easter egg: both sides gave the same things; says so and records the find in the book of secrets. */
    private void pointlessButFair(Player left, Player right, List<ItemStack> leftOffer, List<ItemStack> rightOffer,
                                  TradeSession session) {
        if (!plugin.getConfig().getBoolean("easter-eggs.same-for-same", true)) return;
        if (!TradeRules.identicalSwap(group(leftOffer), group(rightOffer), session.getXpLeft(), session.getXpRight())) {
            return;
        }
        Component line = legacy(config.getMessage("same-for-same", "&7Это было… бессмысленно, но честно."));
        left.sendMessage(line);
        right.sendMessage(line);
        if (Bukkit.getPluginManager().getPlugin("LoveCore") == null) return;
        try {
            for (UUID id : new UUID[] {left.getUniqueId(), right.getUniqueId()}) {
                dev.lovelace.lovecore.api.LoveCore.service(dev.lovelace.lovecore.api.secrets.SecretBook.class)
                        .ifPresent(book -> book.discover(id, "same_for_same"));
            }
        } catch (Throwable t) {
            // An older LoveCore has no book of secrets: the message above is all there is.
        }
    }

    /** Kind of item (one piece, amount ignored) to the total offered, whatever the stacks look like. */
    private static Map<ItemStack, Integer> group(List<ItemStack> offer) {
        Map<ItemStack, Integer> totals = new HashMap<>();
        for (ItemStack stack : offer) {
            if (stack == null || stack.getType().isAir()) continue;
            totals.merge(stack.asOne(), stack.getAmount(), Integer::sum);
        }
        return totals;
    }

    /**
     * Сообщает ядру о завершённой сделке, если LoveCore установлен. Проверка присутствия
     * плагина обязательна: классы {@code lovecore-api} подключены только в scope provided —
     * без ядра на сервере их вообще нет на classpath.
     */
    private void reportTradeToCore(UUID playerId) {
        if (Bukkit.getPluginManager().getPlugin("LoveCore") == null) {
            return;
        }
        try {
            dev.lovelace.lovecore.api.LoveCore.service(dev.lovelace.lovecore.api.stats.StatBus.class)
                    .ifPresent(bus -> bus.record(playerId, dev.lovelace.lovecore.api.stats.Metrics.TRADES_COMPLETED, 1));
        } catch (Throwable t) {
            plugin.getLogger().warning("Не удалось отчитаться перед LoveCore о завершённой сделке: " + t.getMessage());
        }
    }

    public void cancelTrade(TradeSession session, TradeCancelEvent.Reason reason) {
        TradeState state = session.getState();
        if (state == TradeState.COMPLETED || state == TradeState.CANCELLED) return;

        session.setState(TradeState.CANCELLED);

        BukkitTask task = session.getCountdownTask();
        if (task != null) { task.cancel(); session.setCountdownTask(null); }

        Player left  = Bukkit.getPlayer(session.getPlayerLeft());
        Player right = Bukkit.getPlayer(session.getPlayerRight());

        closeInventoriesProgrammatically(session, left, right);

        List<ItemStack> leftItems  = collectSlots(session.getInventory(), session.getSlotsOf(true));
        List<ItemStack> rightItems = collectSlots(session.getInventory(), session.getSlotsOf(false));

        // Return synchronously: a deferred task would run after the player quit/was kicked
        // and the items would be lost. Offline owners get their items persisted instead.
        session.getInventory().clear();
        returnItems(session.getPlayerLeft(),  leftItems,  left);
        returnItems(session.getPlayerRight(), rightItems, right);

        removeSession(session);
        sendCancelMessages(left, right, reason);
        Bukkit.getPluginManager().callEvent(new TradeCancelEvent(session, reason));
    }

    private void sendCancelMessages(Player left, Player right, TradeCancelEvent.Reason reason) {
        String key = switch (reason) {
            case DAMAGE             -> "trade-cancelled-damage";
            case DISCONNECT         -> "trade-cancelled-disconnect";
            case INSUFFICIENT_XP    -> "trade-cancelled-insufficient-xp";
            case INACTIVITY         -> "trade-cancelled-inactivity";
            case STACK_LIMIT        -> "trade-cancelled-stack-limit";
            case CLAN_ENEMY         -> "clan-enemy-blocked";
            default                 -> "trade-cancelled-player";
        };
        if (left  != null) left.sendMessage(msg(key, "", ""));
        if (right != null) right.sendMessage(msg(key, "", ""));
    }

    /** Periodic check that cancels ACTIVE trades that have had no activity within the configured timeout. */
    private void checkInactiveSessions() {
        int timeoutSeconds = config.getInactivityTimeoutSeconds();
        if (timeoutSeconds <= 0) return;

        long timeoutMillis = timeoutSeconds * 1000L;
        long now = System.currentTimeMillis();

        for (TradeSession session : new HashSet<>(activeSessions.values())) {
            if (session.getState() != TradeState.ACTIVE) continue;
            if (now - session.getLastActivity() >= timeoutMillis) {
                cancelTrade(session, TradeCancelEvent.Reason.INACTIVITY);
            }
        }
    }

    /** Levels a Shift-click on the XP button changes the offer by. */
    public int xpShiftStep() {
        return config.getXpShiftStep();
    }

    // ── XP offer button ───────────────────────────────────────────────────────

    /**
     * A click on the XP button: {@code delta} levels are added to (or taken off) the player's offer. Levels are only taken at
     * completion, so nothing needs refunding on cancel; the amount is re-validated then. Changing the offer unconfirms BOTH
     * sides, so nobody can confirm an offer that has just changed under them.
     */
    public void adjustXp(Player player, TradeSession session, int delta) {
        if (session.getState() != TradeState.ACTIVE || delta == 0) return;

        boolean isLeft = session.isLeftPlayer(player.getUniqueId());
        int current = isLeft ? session.getXpLeft() : session.getXpRight();
        int maxPerSide = config.getMaxXpLevelsPerSide();
        int cap = TradeRules.xpOfferCap(player.getLevel(), maxPerSide);
        int next = TradeRules.nextXpOffer(current, delta, player.getLevel(), maxPerSide);

        if (next == current) {
            player.sendMessage(delta > 0
                ? legacy(config.getMessage("xp-max-reached", "&cБольше предложить нельзя: предел &e{limit} &cур. опыта.")
                    .replace("{limit}", String.valueOf(cap)))
                : legacy(config.getMessage("xp-min-reached", "&cОпыт в предложении уже 0.")));
            return;
        }

        session.touch();
        if (isLeft) session.setXpLeft(next);
        else        session.setXpRight(next);

        dropReady(session, (side, ready) -> TradeInventory.updateStatusSlot(session.getInventory(), side, ready));

        Player left  = Bukkit.getPlayer(session.getPlayerLeft());
        Player right = Bukkit.getPlayer(session.getPlayerRight());
        TradeInventory.updateXpSlot(session.getInventory(), isLeft, next, player.getLevel());
        TradeInventory.refreshInfoSlots(session.getInventory(), session, left, right, modifiers, config.getClanAllyBonus());
    }

    // ── Item change handler ────────────────────────────────────────────────────

    /**
     * Synchronously drops the ready flag of BOTH sides. Must run inside the click handler,
     * before the change is applied, so nobody can confirm (or start the countdown on) an
     * offer they have not seen. Only the info refresh stays deferred.
     *
     * <p>The changer's own flag is dropped too: they confirmed the offer as it was, and keeping that
     * confirmation across their own edit let a stale "ready" ride along with a different offer. This
     * matches the experience-offer path ({@code adjustXp}), which already reset both sides.
     */
    public void resetReady(TradeSession session) {
        session.touch();
        dropReady(session, (left, ready) -> TradeInventory.updateStatusSlot(session.getInventory(), left, ready));
    }

    /** Clears every raised ready flag and reports each side that changed; no Bukkit access, so it is unit-testable. */
    static void dropReady(TradeSession session, java.util.function.BiConsumer<Boolean, Boolean> onDropped) {
        for (boolean left : new boolean[] {true, false}) {
            if (session.isReadyOf(left)) {
                session.setReady(left, false);
                onDropped.accept(left, false);
            }
        }
    }

    public void handleItemChange(TradeSession session, boolean changerIsLeft) {
        session.touch();
        boolean otherReady = session.isReadyOf(!changerIsLeft);
        if (otherReady) {
            session.setReady(!changerIsLeft, false);
            TradeInventory.updateStatusSlot(session.getInventory(), !changerIsLeft, false);
        }
        Player left  = Bukkit.getPlayer(session.getPlayerLeft());
        Player right = Bukkit.getPlayer(session.getPlayerRight());
        TradeInventory.refreshInfoSlots(session.getInventory(), session, left, right, modifiers, config.getClanAllyBonus());

        notifyStackLimitState(session, changerIsLeft, changerIsLeft ? left : right);
    }

    /**
     * Предупреждает игрока в момент превышения лимита стаков — не на каждый клик,
     * а только при переходе «в пределах лимита → сверх лимита».
     */
    private void notifyStackLimitState(TradeSession session, boolean isLeft, Player player) {
        if (player == null) return;

        UUID uuid = player.getUniqueId();
        boolean over = restrictions.exceedsStackLimit(player, session.getInventory(), itemSlotsOf(session, isLeft));
        boolean wasOver = Boolean.TRUE.equals(stackLimitWarned.get(uuid));

        if (over && !wasOver) {
            sendStackLimitMessage(player, session, isLeft);
            stackLimitWarned.put(uuid, true);
        } else if (!over && wasOver) {
            stackLimitWarned.remove(uuid);
        }
    }

    private void sendStackLimitMessage(Player player, TradeSession session, boolean isLeft) {
        int limit = restrictions.effectiveStackLimit(player);
        if (limit <= 0) return;
        int current = restrictions.countStacks(session.getInventory(), itemSlotsOf(session, isLeft));
        player.sendMessage(msg("stack-limit-exceeded", Map.of(
            "{max}",     String.valueOf(limit),
            "{current}", String.valueOf(current))));
    }

    /**
     * Не даёт shift-кликом докинуть предметы, когда лимит стаков уже выбран.
     * Возвращает true, если перенос нужно отменить.
     */
    public boolean rejectShiftClickOverLimit(TradeSession session, boolean isLeft, Player player) {
        int limit = restrictions.effectiveStackLimit(player);
        if (limit <= 0) return false;
        if (restrictions.countStacks(session.getInventory(), itemSlotsOf(session, isLeft)) < limit) return false;

        sendStackLimitMessage(player, session, isLeft);
        return true;
    }

    /** Whether the two players' clans are currently in a hostile relationship, per config + integration. */
    private boolean isClanEnemy(Player a, Player b) {
        if (!config.isClanEnabled() || !config.isClanEnemyBlock()) return false;
        ClanIntegration clan = plugin.getClanIntegration();
        return clan != null && clan.isEnemy(a, b);
    }

    private static int[] itemSlotsOf(TradeSession session, boolean isLeft) {
        return session.getSlotsOf(isLeft);
    }

    /** Politeness step 0..6 from LoveBehavior (via LoveCore); neutral when it is not installed. */
    private static int politenessLevel(Player player) {
        return dev.lovelace.lovecore.api.LoveCore.service(dev.lovelace.lovecore.api.social.BehaviorLevels.class)
                .map(levels -> levels.politenessLevel(player.getUniqueId()))
                .orElse(3);
    }

    /**
     * Общие проверки перед стартом торговли: PvP и кулдаун пары.
     * Сообщение получает инициатор действия — отправитель запроса или принимающий.
     */
    private boolean passesPreTradeChecks(Player actor, Player other) {
        if (restrictions.isInCombat(actor)) {
            actor.sendMessage(msg("trade-blocked-combat-self", "", ""));
            return false;
        }
        if (restrictions.isInCombat(other)) {
            actor.sendMessage(msg("trade-blocked-combat-other", "{player}", other.getName()));
            return false;
        }

        long remaining = restrictions.remainingCooldownSeconds(actor, other);
        if (remaining > 0) {
            actor.sendMessage(msg("trade-cooldown", Map.of(
                "{player}", other.getName(),
                "{time}",   formatDuration(remaining))));
            return false;
        }
        return true;
    }

    private static String formatDuration(long seconds) {
        if (seconds < 60) return seconds + " сек";
        long minutes = seconds / 60;
        long rest    = seconds % 60;
        return rest == 0 ? minutes + " мин" : minutes + " мин " + rest + " сек";
    }

    // ── Player lifecycle hooks ─────────────────────────────────────────────────

    public void onPlayerQuit(Player player) {
        UUID uuid = player.getUniqueId();
        // Clean up a request where the quitting player is the receiver
        TradeRequest asReceiver = pendingRequests.remove(uuid);
        if (asReceiver != null) asReceiver.cancelExpiryTask();

        // Also clean up any pending requests where the quitting player was the sender,
        // otherwise the receiver's request would linger until it naturally times out.
        Iterator<Map.Entry<UUID, TradeRequest>> it = pendingRequests.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, TradeRequest> entry = it.next();
            TradeRequest request = entry.getValue();
            if (!request.getSender().equals(uuid)) continue;

            request.cancelExpiryTask();
            it.remove();

            Player receiver = Bukkit.getPlayer(entry.getKey());
            if (receiver != null && receiver.isOnline()) {
                receiver.sendMessage(msg("request-cancelled-sender-quit", "{player}", player.getName()));
            }
        }

        TradeSession session = activeSessions.get(uuid);
        if (session != null) cancelTrade(session, TradeCancelEvent.Reason.DISCONNECT);
    }

    public void onPlayerDamage(Player player) {
        TradeSession session = activeSessions.get(player.getUniqueId());
        if (session != null) cancelTrade(session, TradeCancelEvent.Reason.DAMAGE);
    }

    public void onDisable() {
        disabling = true;

        if (inactivityCheckTask != null) {
            inactivityCheckTask.cancel();
            inactivityCheckTask = null;
        }

        for (TradeSession session : new HashSet<>(activeSessions.values())) {
            cancelTrade(session, TradeCancelEvent.Reason.PLUGIN_DISABLED);
        }
        activeSessions.clear();
        pendingRequests.clear();
        stackLimitWarned.clear();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void closeInventoriesProgrammatically(TradeSession session, Player left, Player right) {
        closeIfViewingSession(session, left);
        closeIfViewingSession(session, right);
    }

    /**
     * Only marks/closes a player's inventory if they are actually still looking at this trade's
     * GUI. Without this check, a player whose own action already closed the inventory (e.g. the
     * manual close that triggered this very cancellation) still gets added to
     * {@code programmaticCloseSet}, and since nothing ever consumes that entry for them, it sits
     * in the set until they happen to close some unrelated inventory later — a small unbounded
     * leak whenever that never happens.
     */
    private void closeIfViewingSession(TradeSession session, Player player) {
        if (player == null || !player.isOnline()) return;
        if (!player.getOpenInventory().getTopInventory().equals(session.getInventory())) return;
        programmaticCloseSet.add(player.getUniqueId());
        player.closeInventory();
    }

    private void removeSession(TradeSession session) {
        activeSessions.remove(session.getPlayerLeft());
        activeSessions.remove(session.getPlayerRight());
        stackLimitWarned.remove(session.getPlayerLeft());
        stackLimitWarned.remove(session.getPlayerRight());
    }

    private List<ItemStack> collectSlots(Inventory inv, int[] slots) {
        List<ItemStack> items = new ArrayList<>();
        for (int s : slots) {
            ItemStack item = inv.getItem(s);
            if (item != null && item.getType() != org.bukkit.Material.AIR) {
                items.add(item.clone());
            }
        }
        return items;
    }

    private List<ItemStack> applyItemTax(List<ItemStack> items, double effectiveTax) {
        List<ItemStack> result = new ArrayList<>();
        for (ItemStack item : items) {
            if (item.getMaxStackSize() == 1) {
                // Unstackable items (weapons, armour, tools, etc.) always transfer 1:1
                result.add(item.clone());
            } else {
                int newAmount = modifiers.applyItemTax(item.getAmount(), effectiveTax);
                if (newAmount > 0) {
                    ItemStack copy = item.clone();
                    copy.setAmount(newAmount);
                    result.add(copy);
                }
            }
        }
        return result;
    }

    /**
     * Поверх обычного {@link #applyItemTax}, применяет единый налог LoveCore к монетам
     * (LoveCore.LoveEconomy) в предложении — по ставке {@link dev.lovelace.lovecore.api.economy.TaxOracle#tradeRate(UUID)}
     * получателя (смягчённая для сделок между игроками, кроме ужасной вежливости). Не трогает
     * обычные предметы — только стеки, которые экономика ядра распознаёт как монету. Не
     * изменяет ничего, если LoveCore/TaxOracle/LoveEconomy недоступны.
     */
    private List<ItemStack> applyCoinTax(List<ItemStack> original, List<ItemStack> taxed, UUID receiverId) {
        var economyOpt = dev.lovelace.lovecore.api.LoveCore.service(dev.lovelace.lovecore.api.economy.LoveEconomy.class);
        var taxOpt = dev.lovelace.lovecore.api.LoveCore.service(dev.lovelace.lovecore.api.economy.TaxOracle.class);
        if (economyOpt.isEmpty() || taxOpt.isEmpty()) {
            return taxed;
        }
        var economy = economyOpt.get();
        var tax = taxOpt.get();

        // Coin tax is computed from the ORIGINAL offered amount (never from an already
        // modified stack) and can only lower what the item tax left, never raise it.
        int originalCoins = 0;
        for (ItemStack item : original) {
            if (economy.isCoin(item)) originalCoins += item.getAmount();
        }
        long allowed = originalCoins > 0 ? tax.applyTradePayout(receiverId, originalCoins) : 0;

        List<ItemStack> result = new ArrayList<>();
        for (ItemStack item : taxed) {
            if (!economy.isCoin(item)) {
                result.add(item);
                continue;
            }
            int amount = (int) Math.min(item.getAmount(), allowed);
            allowed -= amount;
            if (amount > 0) {
                ItemStack copy = item.clone();
                copy.setAmount(amount);
                result.add(copy);
            }
        }
        return result;
    }

    private void giveItems(Player player, List<ItemStack> items) {
        if (items.isEmpty()) return;
        Map<Integer, ItemStack> overflow = player.getInventory().addItem(items.toArray(new ItemStack[0]));
        if (!overflow.isEmpty()) {
            player.sendMessage(msg("inventory-full", "", ""));
            for (ItemStack leftover : overflow.values()) {
                player.getWorld().dropItemNaturally(player.getLocation(), leftover);
            }
        }
    }

    private void returnItems(UUID ownerUuid, List<ItemStack> items, Player onlinePlayer) {
        if (items.isEmpty()) return;
        Player player = onlinePlayer != null && onlinePlayer.isOnline()
            ? onlinePlayer
            : Bukkit.getPlayer(ownerUuid);
        if (player != null && player.isOnline()) {
            giveItems(player, items);
            return;
        }
        // Owner is offline: persist to the mailbox, delivered on next join.
        pendingReturns.add(ownerUuid, items);
        plugin.getLogger().warning(() -> "Игрок " + ownerUuid + " оффлайн, " + items.size()
            + " предмет(ов) сохранены для выдачи при входе.");
    }

    /** Delivers items stored for an offline player (called on join). */
    public void deliverPendingReturns(Player player) {
        List<ItemStack> items = pendingReturns.take(player.getUniqueId());
        if (!items.isEmpty()) giveItems(player, items);
    }

    /** Deduct XP levels from player, clamped at 0. */
    private void deductXpLevels(Player player, int levels) {
        if (levels <= 0) return;
        player.setLevel(Math.max(0, player.getLevel() - levels));
    }

    private Component msg(String key, String placeholder, String value) {
        String raw = config.getMessage(key);
        if (!placeholder.isEmpty()) raw = raw.replace(placeholder, value);
        return legacy(raw);
    }

    private Component msg(String key, Map<String, String> placeholders) {
        String raw = config.getMessage(key);
        for (Map.Entry<String, String> entry : placeholders.entrySet()) {
            raw = raw.replace(entry.getKey(), entry.getValue());
        }
        return legacy(raw);
    }

    private static Component legacy(String s) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(s);
    }
}
