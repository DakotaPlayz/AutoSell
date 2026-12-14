package us.thezircon.play.autosell;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

public final class AutoSell extends JavaPlugin implements TabExecutor {
    private static final String SHOP_VERSION = "26.4-economy-2.1.1";
    private static final String SHOP_CLASS = "us.thezircon.play.simplisticshops.SimplisticShops";
    private enum Mode { OFF, ON, ALL }
    private final Map<UUID, Mode> modes = new HashMap<>();
    private final Set<Material> protectedMaterials = EnumSet.noneOf(Material.class);
    private Plugin shops;
    private Method quote, sell, economy;
    private File dataFile;
    private boolean bridgeFailed;

    @Override public void onEnable() {
        saveDefaultConfig();
        shops = Bukkit.getPluginManager().getPlugin("SimplisticShops");
        try {
            if (shops == null || !shops.isEnabled() || !SHOP_CLASS.equals(shops.getClass().getName())
                    || !SHOP_VERSION.equals(shops.getDescription().getVersion()))
                throw new IllegalStateException("Expected SimplisticShops " + SHOP_VERSION);
            Class<?> type = shops.getClass();
            quote = type.getDeclaredMethod("sellPrice", Player.class, ItemStack.class);
            sell = type.getDeclaredMethod("sellItems", Player.class, Inventory.class, boolean.class);
            economy = type.getMethod("getEconomy");
            if (quote.getReturnType() != double.class || sell.getReturnType() != void.class
                    || !quote.trySetAccessible() || !sell.trySetAccessible())
                throw new IllegalStateException("Incompatible shop transaction implementation");
        } catch (ReflectiveOperationException | RuntimeException ex) {
            getLogger().log(Level.SEVERE, "AutoSell disabled: incompatible SimplisticShops. No items will be sold.", ex);
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        for (String name : getConfig().getStringList("protected-materials")) {
            Material material = Material.matchMaterial(name);
            if (material != null) protectedMaterials.add(material);
            else getLogger().warning("Unknown protected material: " + name);
        }
        dataFile = new File(getDataFolder(), "players.yml");
        YamlConfiguration data = YamlConfiguration.loadConfiguration(dataFile);
        for (String id : data.getKeys(false)) {
            try { Mode mode = Mode.valueOf(data.getString(id, "OFF")); if (mode != Mode.OFF) modes.put(UUID.fromString(id), mode); }
            catch (IllegalArgumentException ignored) { getLogger().warning("Ignoring invalid player setting: " + id); }
        }
        Objects.requireNonNull(getCommand("autosell")).setExecutor(this);
        Objects.requireNonNull(getCommand("autosell")).setTabCompleter(this);
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 20L, Math.max(20L, getConfig().getLong("interval-ticks", 40L)));
        getLogger().info("Using SimplisticShops " + SHOP_VERSION + " native sale transactions.");
    }

    private void saveModes() {
        if (dataFile == null) return;
        YamlConfiguration data = new YamlConfiguration();
        modes.forEach((id, mode) -> data.set(id.toString(), mode.name()));
        try { data.save(dataFile); }
        catch (IOException ex) { getLogger().log(Level.SEVERE, "Could not save AutoSell preferences", ex); }
    }

    private void tick() {
        if (bridgeFailed || !shops.isEnabled()) return;
        try {
            // The shop can wait for Vault's economy provider at startup.
            if (economy.invoke(null) == null) return;
            for (Player p : Bukkit.getOnlinePlayers()) {
                Mode mode = modes.getOrDefault(p.getUniqueId(), Mode.OFF);
                if (mode == Mode.OFF || !p.hasPermission("autosell.use") || p.isDead()) continue;
                if (mode == Mode.ALL && !p.hasPermission("autosell.all")) continue;
                if (p.getGameMode() != GameMode.SURVIVAL && p.getGameMode() != GameMode.ADVENTURE) continue;
                if (getConfig().getStringList("disabled-worlds").contains(p.getWorld().getName())) continue;
                // Don't sell while a container/shop menu is open or a stack is on the cursor.
                if (p.getOpenInventory().getTopInventory().getType() != InventoryType.CRAFTING || !empty(p.getItemOnCursor())) continue;
                // A full storage inventory has no empty hotbar or main inventory slots.
                // Partial stacks count as occupied; armor and offhand are not storage.
                if (!isStorageFull(p.getInventory())) continue;
                sellEligible(p, mode);
            }
        } catch (ReflectiveOperationException | RuntimeException ex) {
            // Do not retry an uncertain economy transaction automatically.
            bridgeFailed = true;
            Throwable cause = ex instanceof InvocationTargetException invocation && invocation.getCause() != null ? invocation.getCause() : ex;
            getLogger().log(Level.SEVERE, "AutoSell halted after a shop bridge error. Check transactions before restarting.", cause);
            for (Player p : Bukkit.getOnlinePlayers()) if (modes.containsKey(p.getUniqueId())) p.sendMessage("§cAutoSell halted due to a shop error. Contact an administrator.");
        }
    }

    private static boolean empty(ItemStack stack) { return stack == null || stack.getType().isAir() || stack.getAmount() <= 0; }

    private static boolean isStorageFull(PlayerInventory inventory) {
        for (ItemStack stack : inventory.getStorageContents()) {
            if (empty(stack)) return false;
        }
        return true;
    }

    private void sellEligible(Player p, Mode mode) throws ReflectiveOperationException {
        PlayerInventory live = p.getInventory();
        ItemStack[] storage = live.getStorageContents();
        BitSet eligible = new BitSet(storage.length);
        for (int i = 0; i < storage.length; i++) {
            ItemStack stack = storage[i];
            if (empty(stack)) continue;
            if (mode == Mode.ON && (stack.hasItemMeta() || protectedMaterials.contains(stack.getType()))) continue;
            double unit = (double) quote.invoke(shops, p, stack);
            if (Double.isFinite(unit) && unit > 0) eligible.set(i);
        }
        if (eligible.isEmpty()) return;
        // SimplisticShops 2.1.1 sellItems reads getHolder/getStorageContents/getItem,
        // deposits once through Vault, then clears sold slots via setItem. A narrow
        // live inventory view hides protected slots without moving or duplicating items.
        Inventory filtered = (Inventory) Proxy.newProxyInstance(Inventory.class.getClassLoader(), new Class<?>[]{Inventory.class}, (proxy, method, args) -> {
            return switch (method.getName()) {
                case "getHolder" -> null;
                case "getStorageContents" -> {
                    ItemStack[] visible = new ItemStack[storage.length];
                    for (int i = eligible.nextSetBit(0); i >= 0; i = eligible.nextSetBit(i + 1)) visible[i] = live.getItem(i);
                    yield visible;
                }
                case "getItem" -> {
                    int slot = (Integer) args[0];
                    yield slot >= 0 && slot < storage.length && eligible.get(slot) ? live.getItem(slot) : null;
                }
                case "setItem" -> {
                    int slot = (Integer) args[0];
                    if (slot < 0 || slot >= storage.length || !eligible.get(slot) || args[1] != null)
                        throw new IllegalStateException("Unexpected SimplisticShops inventory mutation");
                    live.setItem(slot, null);
                    yield null;
                }
                default -> throw new UnsupportedOperationException("Unexpected SimplisticShops inventory method: " + method.getName());
            };
        });
        // Same method used by the shop's /sellall command. It owns pricing,
        // permission checks, rounding, economy payout and successful item removal.
        sell.invoke(shops, p, filtered, false);
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) { sender.sendMessage("Players only."); return true; }
        if (!p.hasPermission("autosell.use")) { p.sendMessage("§cNo permission."); return true; }
        Mode current = modes.getOrDefault(p.getUniqueId(), Mode.OFF);
        String action = args.length == 0 ? (current == Mode.OFF ? "on" : "off") : args[0].toLowerCase(Locale.ROOT);
        if (action.equals("status")) {
            p.sendMessage("§6AutoSell §7» §f" + current + (bridgeFailed ? " (halted: shop error)" : ""));
            return true;
        }
        if (args.length > 1 || !Set.of("on", "off", "all").contains(action)) return false;
        if (action.equals("all") && !p.hasPermission("autosell.all")) { p.sendMessage("§cNo permission for full-inventory selling."); return true; }
        if (!action.equals("off") && bridgeFailed) { p.sendMessage("§cAutoSell halted due to a shop error."); return true; }
        Mode next = Mode.valueOf(action.toUpperCase(Locale.ROOT));
        if (next == Mode.OFF) modes.remove(p.getUniqueId()); else modes.put(p.getUniqueId(), next);
        saveModes();
        switch (next) {
            case OFF -> p.sendMessage("§6AutoSell §7» §cDisabled.");
            case ON -> p.sendMessage("§6AutoSell §7» §aEnabled. Shop-priced items sell when your inventory is full. Modified items are protected.");
            case ALL -> p.sendMessage("§6AutoSell §7» §eALL mode: when your inventory is full, every shop-matching storage item can sell, including hotbar and exact-match custom items. Use /autosell off to stop.");
        }
        return true;
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length != 1 || !sender.hasPermission("autosell.use")) return List.of();
        return List.of("on", "off", "all", "status").stream().filter(a -> !a.equals("all") || sender.hasPermission("autosell.all"))
                .filter(a -> a.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
    }
}
