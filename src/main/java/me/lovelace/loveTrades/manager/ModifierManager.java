package me.lovelace.loveTrades.manager;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.bukkit.inventory.ItemStack;
import me.lovelace.loveTrades.LoveTrades;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class ModifierManager {

    private final LoveTrades plugin;
    private final ConfigManager configManager;

    private final File playersFile;
    private YamlConfiguration playersConfig;
    private final Map<UUID, Double> playerTaxCache = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> requestsEnabledCache = new ConcurrentHashMap<>();

    private static final String MIGRATED_KEY = "level-tax-migrated";
    /** The values LoveBehavior's level commands used to set. */
    private static final Set<Double> LEVEL_COMMAND_TAXES = Set.of(30.0, 28.0, 25.0, 20.0, 15.0, 10.0, 5.0);

    public ModifierManager(LoveTrades plugin, ConfigManager configManager) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.playersFile = new File(plugin.getDataFolder(), "data/players.yml");
        loadPlayersData();
    }

    private void loadPlayersData() {
        if (!playersFile.exists()) {
            playersFile.getParentFile().mkdirs();
            playersConfig = new YamlConfiguration();
            playersConfig.set(MIGRATED_KEY, true);
            return;
        }
        playersConfig = YamlConfiguration.loadConfiguration(playersFile);
        if (dropLevelTaxes(playersConfig)) savePlayersData();
        ConfigurationSection section = playersConfig.getConfigurationSection("players");
        if (section == null) return;
        for (String key : section.getKeys(false)) {
            try {
                UUID uuid = UUID.fromString(key);
                double tax = section.getDouble(key + ".tax", 0.0);
                playerTaxCache.put(uuid, tax);
                if (section.isSet(key + ".requests-enabled")) {
                    requestsEnabledCache.put(uuid, section.getBoolean(key + ".requests-enabled", true));
                }
            } catch (IllegalArgumentException ignored) {}
        }
    }

    public void savePlayersData() {
        try {
            playersConfig.save(playersFile);
        } catch (IOException e) {
            plugin.getLogger().warning("Не удалось сохранить players.yml: " + e.getMessage());
        }
    }

    /**
     * Personal taxes that LoveBehavior used to write with {@code lovetradesadmin modifier set} on a level change.
     * The level tax is computed live now, so a stored copy would be charged twice. Runs once per players.yml.
     *
     * @return true when the file changed and has to be saved
     */
    static boolean dropLevelTaxes(YamlConfiguration players) {
        if (players.getBoolean(MIGRATED_KEY, false)) return false;
        ConfigurationSection section = players.getConfigurationSection("players");
        if (section != null) {
            for (String key : section.getKeys(false)) {
                if (section.isSet(key + ".tax") && LEVEL_COMMAND_TAXES.contains(section.getDouble(key + ".tax"))) {
                    section.set(key + ".tax", null);
                }
            }
        }
        players.set(MIGRATED_KEY, true);
        return true;
    }

    /**
     * Effective tax applied to items/XP received by this player.
     * = politeness-level tax + group tax + individual tax + extraModifier (pass ally bonus here as a negative value).
     * The lowest level (Изгой) always pays exactly its own rate. Returns 0 if lovetrades.bypass.tax is set.
     */
    public double getEffectiveTax(Player receiver, double extraModifier) {
        // The tax is a fee, so the unified LoveCore bypass lifts it like the permission does (main thread).
        boolean bypass = receiver.hasPermission("lovetrades.bypass.tax")
                || dev.lovelace.lovecore.api.LoveCore.bypassing(receiver);
        if (bypass) return 0.0;
        double groupTax  = resolveGroupTax(receiver);
        double playerTax = playerTaxCache.getOrDefault(receiver.getUniqueId(), 0.0);
        return combine(politenessLevel(receiver.getUniqueId()), configManager.getTaxByPoliteness(),
                groupTax + playerTax + extraModifier);
    }

    static double combine(int level, double[] scale, double modifiers) {
        int index = Math.max(0, Math.min(scale.length - 1, level));
        return index == 0 ? scale[0] : scale[index] + modifiers;
    }

    /** Politeness step 0..6 from LoveBehavior (via LoveCore); neutral when it is not installed. */
    static int politenessLevel(UUID uuid) {
        return dev.lovelace.lovecore.api.LoveCore.service(dev.lovelace.lovecore.api.social.BehaviorLevels.class)
                .map(levels -> levels.politenessLevel(uuid))
                .orElse(3);
    }

    /** Convenience overload with no extra modifier. */
    public double getEffectiveTax(Player receiver) {
        return getEffectiveTax(receiver, 0.0);
    }

    private double resolveGroupTax(Player player) {
        ConfigurationSection groups = configManager.getRaw().getConfigurationSection("modifiers.groups");
        if (groups == null) return 0.0;
        for (String groupName : groups.getKeys(false)) {
            String perm = groups.getString(groupName + ".permission", "");
            if (!perm.isEmpty() && player.hasPermission(perm)) {
                return groups.getDouble(groupName + ".tax", 0.0);
            }
        }
        return 0.0;
    }

    public double getPlayerTax(UUID uuid) {
        return playerTaxCache.getOrDefault(uuid, 0.0);
    }

    public void setPlayerTax(UUID uuid, double tax) {
        playerTaxCache.put(uuid, tax);
        playersConfig.set("players." + uuid + ".tax", tax);
        savePlayersData();
    }

    public void removePlayerTax(UUID uuid) {
        playerTaxCache.remove(uuid);
        playersConfig.set("players." + uuid, null);
        savePlayersData();
    }

    /**
     * Whether this player currently accepts incoming trade requests. Defaults to true.
     */
    public boolean isRequestsEnabled(UUID uuid) {
        return requestsEnabledCache.getOrDefault(uuid, true);
    }

    public void setRequestsEnabled(UUID uuid, boolean enabled) {
        requestsEnabledCache.put(uuid, enabled);
        playersConfig.set("players." + uuid + ".requests-enabled", enabled);
        savePlayersData();
    }

    /**
     * Flips the player's requests-enabled state and returns the new value.
     */
    public boolean toggleRequestsEnabled(UUID uuid) {
        boolean newState = !isRequestsEnabled(uuid);
        setRequestsEnabled(uuid, newState);
        return newState;
    }

    /**
     * Clamps a tax rate to [0, 100]. A negative rate (ally/VIP "bonus") must never multiply
     * traded goods: that would mint items/XP out of nothing, so it is treated as no tax.
     */
    public static double clampRate(double effectiveTax) {
        return Math.max(0.0, Math.min(100.0, effectiveTax));
    }

    /**
     * What is left of an item amount after tax. The withheld part is rounded down, so a single item or level is
     * never taxed away completely below 100%.
     */
    public static int applyItemTax(int amount, double effectiveTax) {
        return amount - (int) Math.floor(amount * clampRate(effectiveTax) / 100.0);
    }

    /** XP levels follow the same rule as items. */
    public static int applyXpTax(int amount, double effectiveTax) {
        return applyItemTax(amount, effectiveTax);
    }

    /**
     * The offer as the receiver gets it. The tax is taken from the total of each kind of item, so splitting a
     * stack across slots does not avoid it. Unstackable items (weapons, armour, tools) always pass 1:1.
     */
    public static List<ItemStack> taxItems(List<ItemStack> offer, double effectiveTax) {
        Map<ItemStack, Integer> withheld = new HashMap<>();
        for (ItemStack item : offer) {
            if (item.getMaxStackSize() > 1) withheld.merge(item.asOne(), item.getAmount(), Integer::sum);
        }
        withheld.replaceAll((kind, total) -> total - applyItemTax(total, effectiveTax));
        List<ItemStack> result = new ArrayList<>();
        for (ItemStack item : offer) {
            ItemStack copy = item.clone();
            if (item.getMaxStackSize() > 1) {
                ItemStack kind = item.asOne();
                int take = Math.min(item.getAmount(), withheld.getOrDefault(kind, 0));
                withheld.merge(kind, -take, Integer::sum);
                if (take == item.getAmount()) continue;
                copy.setAmount(item.getAmount() - take);
            }
            result.add(copy);
        }
        return result;
    }
}
