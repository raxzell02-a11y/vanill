package id.my.javrocksmp.vanilla.waystone;

import id.my.javrocksmp.vanilla.JavRockVanillaPlugin;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.io.File;
import java.io.IOException;
import java.util.*;

public final class WaystoneManager implements Listener {

    private enum ChatMode {
        REGISTER_PASSWORD,
        UNLOCK_PASSWORD,
        RENAME_WAYSTONE
    }

    private record PendingAction(ChatMode mode, String key, String currentKey) {}

    private final JavRockVanillaPlugin plugin;
    private final Map<String, Location> waystones = new LinkedHashMap<>();
    private final Map<String, String> waystoneNames = new HashMap<>();
    private final Map<String, String> waystonePasswords = new HashMap<>();
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private final Map<UUID, List<ItemStack>> savedWaystones = new HashMap<>();
    private final Map<UUID, PendingAction> pendingActions = new HashMap<>();
    private final Map<UUID, String> unlockedPasswordByPlayer = new HashMap<>();
    private final Map<UUID, String> currentMenuKeyByPlayer = new HashMap<>();
    private final Map<String, String> pendingPlacePasswords = new HashMap<>();
    private final NamespacedKey slotKeyKey;
    private File dataFile;

    public WaystoneManager(JavRockVanillaPlugin plugin) {
        this.plugin = plugin;
        this.dataFile = new File(plugin.getDataFolder(), "waystones.yml");
        this.slotKeyKey = new NamespacedKey(plugin, "waystone_slot_key");
    }

    public ItemStack createWaystoneItem() {
        ItemStack item = new ItemStack(Material.LODESTONE, 1);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text("Waystone", NamedTextColor.LIGHT_PURPLE).decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(
                Component.text("Place to register a teleport point (requires password).", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("Right-click to enter password & travel.", NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false)
        ));
        int cmd = plugin.getConfig().getInt("waystones.custom-model-data", 2001);
        meta.setCustomModelData(cmd);
        meta.getPersistentDataContainer().set(plugin.getWaystoneKey(), PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    public void registerRecipes() {
        if (!plugin.getConfig().getBoolean("waystones.enabled", true)) return;
        NamespacedKey key = new NamespacedKey(plugin, "waystone_craft");
        Bukkit.removeRecipe(key);
        ShapedRecipe recipe = new ShapedRecipe(key, createWaystoneItem());
        recipe.shape("EAE", "OLO", "EDE");
        recipe.setIngredient('E', Material.ENDER_PEARL);
        recipe.setIngredient('A', Material.AMETHYST_SHARD);
        recipe.setIngredient('O', Material.OBSIDIAN);
        recipe.setIngredient('L', Material.LODESTONE);
        recipe.setIngredient('D', Material.DIAMOND);
        Bukkit.addRecipe(recipe);
    }

    public void loadWaystones() {
        waystones.clear();
        waystoneNames.clear();
        waystonePasswords.clear();
        if (!dataFile.exists()) return;
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(dataFile);
        String defaultPass = getDefaultPassword();

        for (String key : cfg.getKeys(false)) {
            if ("names".equals(key) || "passwords".equals(key)) continue;
            Location loc = cfg.getLocation(key);
            if (loc != null && loc.getWorld() != null) {
                waystones.put(key, loc);
                String customName = cfg.getString("names." + key);
                if (customName != null && !customName.isBlank()) {
                    waystoneNames.put(key, customName);
                }
                String pass = cfg.getString("passwords." + key);
                if (pass == null || pass.isBlank()) {
                    pass = defaultPass;
                }
                waystonePasswords.put(key, pass);
            }
        }

        // Juga dukung migrasi/override dari config.yml -> waystones.entries.<key>.password / name
        ConfigurationSection entries = plugin.getConfig().getConfigurationSection("waystones.entries");
        if (entries != null) {
            for (String key : entries.getKeys(false)) {
                if (!waystones.containsKey(key)) continue;
                String cfgPass = entries.getString(key + ".password");
                if (cfgPass != null && !cfgPass.isBlank()) {
                    waystonePasswords.put(key, cfgPass.trim());
                }
                String cfgName = entries.getString(key + ".name");
                if (cfgName != null && !cfgName.isBlank()) {
                    waystoneNames.put(key, cfgName.trim());
                }
            }
        }

        saveWaystones();
    }

    public void saveWaystones() {
        YamlConfiguration cfg = new YamlConfiguration();
        String defaultPass = getDefaultPassword();
        for (Map.Entry<String, Location> entry : waystones.entrySet()) {
            String key = entry.getKey();
            cfg.set(key, entry.getValue());
            String customName = waystoneNames.get(key);
            if (customName != null && !customName.isBlank()) {
                cfg.set("names." + key, customName);
            }
            String pass = waystonePasswords.get(key);
            if (pass == null || pass.isBlank()) {
                pass = defaultPass;
            }
            cfg.set("passwords." + key, pass);
        }
        try {
            cfg.save(dataFile);
        } catch (IOException e) {
            plugin.getLogger().warning("Failed saving waystones.yml: " + e.getMessage());
        }
    }

    private String getDefaultPassword() {
        String p = plugin.getConfig().getString("waystones.default-password", "TIMA");
        return (p == null || p.isBlank()) ? "TIMA" : p.trim();
    }

    private String locKey(Location loc) {
        return loc.getWorld().getName() + "_" + loc.getBlockX() + "_" + loc.getBlockY() + "_" + loc.getBlockZ();
    }

    private String defaultLabel(Location loc) {
        return loc.getWorld().getName() + " [" + loc.getBlockX() + ", " + loc.getBlockY() + ", " + loc.getBlockZ() + "]";
    }

    private String displayNameFor(String key, Location loc) {
        String custom = waystoneNames.get(key);
        if (custom != null && !custom.isBlank()) {
            return custom;
        }
        return defaultLabel(loc);
    }

    private String passwordFor(String key) {
        String pass = waystonePasswords.get(key);
        if (pass == null || pass.isBlank()) {
            pass = getDefaultPassword();
            waystonePasswords.put(key, pass);
        }
        return pass;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        ItemStack hand = event.getItemInHand();
        if (!hand.hasItemMeta()) return;
        if (!hand.getItemMeta().getPersistentDataContainer().has(plugin.getWaystoneKey(), PersistentDataType.BYTE)) return;

        Player player = event.getPlayer();
        Block placed = event.getBlockPlaced();
        String key = locKey(placed.getLocation());

        // Jika blok ini baru saja selesai didaftarkan password-nya via chat, izinkan penempatan
        String confirmedPass = pendingPlacePasswords.remove(key);
        if (confirmedPass != null && !confirmedPass.isBlank()) {
            Location tpLoc = placed.getLocation().add(0.5, 1.0, 0.5);
            waystones.put(key, tpLoc);
            waystoneNames.putIfAbsent(key, defaultLabel(tpLoc));
            waystonePasswords.put(key, confirmedPass);
            saveWaystones();
            player.sendMessage("§dWaystone terdaftar dengan password tim/kode: §f" + confirmedPass);
            return;
        }

        // Wajib daftar password dulu sebelum blok waystone dipasang
        event.setCancelled(true);
        pendingActions.put(player.getUniqueId(), new PendingAction(ChatMode.REGISTER_PASSWORD, key, null));
        player.sendMessage("§ePendaftaran Waystone: ketik §fpassword/kode tim §edi chat untuk mendaftarkan Waystone ini (atau ketik §ccancel §euntuk batal).");
    }

    @EventHandler
    public void onBreak(BlockBreakEvent event) {
        Block b = event.getBlock();
        String key = locKey(b.getLocation());
        if (waystones.remove(key) != null) {
            waystoneNames.remove(key);
            waystonePasswords.remove(key);
            saveWaystones();
            event.getPlayer().sendMessage("§7Waystone removed.");
        }
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getClickedBlock() == null) return;
        String key = locKey(event.getClickedBlock().getLocation());
        if (!waystones.containsKey(key)) return;
        event.setCancelled(true);

        Player player = event.getPlayer();
        String unlockedPass = unlockedPasswordByPlayer.get(player.getUniqueId());
        if (unlockedPass == null || unlockedPass.isBlank()) {
            currentMenuKeyByPlayer.put(player.getUniqueId(), key);
            pendingActions.put(player.getUniqueId(), new PendingAction(ChatMode.UNLOCK_PASSWORD, key, key));
            player.sendMessage("§eMasukkan §fpassword/kode tim §edi chat untuk membuka daftar Waystone tim kamu (atau ketik §ccancel §euntuk batal).");
            return;
        }

        openWaystoneMenu(player, key, unlockedPass);
    }

    private void openWaystoneMenu(Player player, String currentKey, String activePassword) {
        currentMenuKeyByPlayer.put(player.getUniqueId(), currentKey);
        Inventory gui = Bukkit.createInventory(null, 27, Component.text("Waystones", NamedTextColor.DARK_PURPLE));
        int slot = 0;

        for (Map.Entry<String, Location> entry : waystones.entrySet()) {
            if (slot >= 27) break;
            String key = entry.getKey();
            String entryPass = passwordFor(key);
            if (!entryPass.equals(activePassword)) continue;

            Location loc = entry.getValue();
            boolean isCurrent = key.equals(currentKey);

            ItemStack icon = new ItemStack(isCurrent ? Material.LODESTONE : Material.ENDER_EYE);
            ItemMeta meta = icon.getItemMeta();
            String label = displayNameFor(key, loc);
            meta.displayName(Component.text(label, isCurrent ? NamedTextColor.LIGHT_PURPLE : NamedTextColor.AQUA)
                    .decoration(TextDecoration.ITALIC, false));

            List<Component> lore = new ArrayList<>();
            lore.add(Component.text(defaultLabel(loc), NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
            lore.add(Component.text("Password/Tim: " + entryPass, NamedTextColor.LIGHT_PURPLE).decoration(TextDecoration.ITALIC, false));
            if (isCurrent) {
                lore.add(Component.text("Waystone saat ini", NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false));
                lore.add(Component.text("Klik Kanan: Ganti / beri nama", NamedTextColor.YELLOW).decoration(TextDecoration.ITALIC, false));
            } else {
                lore.add(Component.text("Klik Kiri: Teleport", NamedTextColor.GREEN).decoration(TextDecoration.ITALIC, false));
                lore.add(Component.text("Klik Kanan: Ganti / beri nama", NamedTextColor.YELLOW).decoration(TextDecoration.ITALIC, false));
            }
            meta.lore(lore);
            meta.getPersistentDataContainer().set(slotKeyKey, PersistentDataType.STRING, key);
            icon.setItemMeta(meta);
            gui.setItem(slot++, icon);
        }

        // Tombol ganti password/tim di slot 26
        ItemStack lockBtn = new ItemStack(Material.TRIPWIRE_HOOK);
        ItemMeta lockMeta = lockBtn.getItemMeta();
        lockMeta.displayName(Component.text("Ganti Password / Tim (" + activePassword + ")", NamedTextColor.YELLOW)
                .decoration(TextDecoration.ITALIC, false));
        lockMeta.lore(List.of(
                Component.text("Klik untuk memasukkan password tim lain.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)
        ));
        lockBtn.setItemMeta(lockMeta);
        gui.setItem(26, lockBtn);

        player.openInventory(gui);
    }

    @EventHandler
    public void onGuiClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!event.getView().title().equals(Component.text("Waystones", NamedTextColor.DARK_PURPLE))) return;
        event.setCancelled(true);

        ItemStack clicked = event.getCurrentItem();
        if (clicked == null || clicked.getType().isAir() || !clicked.hasItemMeta()) return;

        if (clicked.getType() == Material.TRIPWIRE_HOOK) {
            String curKey = currentMenuKeyByPlayer.get(player.getUniqueId());
            pendingActions.put(player.getUniqueId(), new PendingAction(ChatMode.UNLOCK_PASSWORD, curKey, curKey));
            player.closeInventory();
            player.sendMessage("§eMasukkan §fpassword/kode tim §ebaru di chat (atau ketik §ccancel §euntuk batal).");
            return;
        }

        String targetKey = clicked.getItemMeta().getPersistentDataContainer().get(slotKeyKey, PersistentDataType.STRING);
        if (targetKey == null || !waystones.containsKey(targetKey)) return;

        Location loc = waystones.get(targetKey);
        if (loc == null || loc.getWorld() == null) return;

        // Validasi ulang password tim sebelum teleport/rename
        String unlockedPass = unlockedPasswordByPlayer.get(player.getUniqueId());
        String targetPass = passwordFor(targetKey);
        if (unlockedPass == null || !unlockedPass.equals(targetPass)) {
            player.closeInventory();
            unlockedPasswordByPlayer.remove(player.getUniqueId());
            pendingActions.put(player.getUniqueId(), new PendingAction(ChatMode.UNLOCK_PASSWORD, targetKey, targetKey));
            player.sendMessage("§cPassword tidak cocok dengan Waystone ini. Masukkan password yang sesuai di chat.");
            return;
        }

        // Klik Kanan -> Ganti / beri nama Waystone via chat
        if (event.isRightClick()) {
            String curKey = currentMenuKeyByPlayer.get(player.getUniqueId());
            pendingActions.put(player.getUniqueId(), new PendingAction(ChatMode.RENAME_WAYSTONE, targetKey, curKey));
            player.closeInventory();
            player.sendMessage("§eKetik nama baru untuk Waystone di chat (atau ketik §ccancel §euntuk batal).");
            return;
        }

        // Klik Kiri -> Teleport ke Waystone
        if (!event.isLeftClick()) return;

        if (clicked.getType() == Material.LODESTONE) {
            player.sendMessage("§7Kamu sudah berada di Waystone ini.");
            return;
        }

        long cdMs = plugin.getConfig().getLong("waystones.teleport-cooldown-seconds", 5) * 1000L;
        long now = System.currentTimeMillis();
        if (cooldowns.containsKey(player.getUniqueId()) && now - cooldowns.get(player.getUniqueId()) < cdMs) {
            player.sendMessage("§cWaystone is on cooldown!");
            return;
        }

        cooldowns.put(player.getUniqueId(), now);
        player.closeInventory();
        player.teleport(loc);
        player.playSound(loc, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1f);
        player.sendMessage("§bTeleported to §f" + displayNameFor(targetKey, loc) + "§b!");
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChatAction(AsyncChatEvent event) {
        Player player = event.getPlayer();
        PendingAction action = pendingActions.get(player.getUniqueId());
        if (action == null) return;

        event.setCancelled(true);
        String rawInput = PlainTextComponentSerializer.plainText().serialize(event.message()).trim();
        final String trimmed = rawInput.length() > 32 ? rawInput.substring(0, 32) : rawInput;

        Bukkit.getScheduler().runTask(plugin, () -> {
            pendingActions.remove(player.getUniqueId());

            if (trimmed.equalsIgnoreCase("cancel")) {
                player.sendMessage("§7Aksi Waystone dibatalkan.");
                return;
            }

            if (trimmed.isEmpty()) {
                player.sendMessage("§cInput tidak boleh kosong.");
                return;
            }

            switch (action.mode()) {
                case REGISTER_PASSWORD -> {
                    pendingPlacePasswords.put(action.key(), trimmed);
                    player.sendMessage("§aPassword terdaftar: §f" + trimmed + "§a. Silakan klik/pasang blok Waystone-nya sekali lagi.");
                }
                case UNLOCK_PASSWORD -> {
                    unlockedPasswordByPlayer.put(player.getUniqueId(), trimmed);
                    player.sendMessage("§aPassword aktif: §f" + trimmed + "§a. Menampilkan Waystone dengan password tersebut.");
                    openWaystoneMenu(player, action.currentKey(), trimmed);
                }
                case RENAME_WAYSTONE -> {
                    if (!waystones.containsKey(action.key())) {
                        player.sendMessage("§cWaystone tersebut sudah tidak ada.");
                        return;
                    }
                    waystoneNames.put(action.key(), trimmed);
                    saveWaystones();
                    player.sendMessage("§aNama Waystone diubah menjadi §f" + trimmed + "§a!");
                    String activePass = unlockedPasswordByPlayer.getOrDefault(player.getUniqueId(), passwordFor(action.key()));
                    openWaystoneMenu(player, action.currentKey(), activePass);
                }
            }
        });
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        pendingActions.remove(id);
        unlockedPasswordByPlayer.remove(id);
        currentMenuKeyByPlayer.remove(id);
    }

    public boolean isWaystoneItem(ItemStack item) {
        if (item == null || item.getType().isAir() || !item.hasItemMeta()) return false;
        return item.getItemMeta().getPersistentDataContainer().has(plugin.getWaystoneKey(), PersistentDataType.BYTE);
    }

    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent event) {
        if (event.getKeepInventory()) return;

        Player player = event.getEntity();
        List<ItemStack> toKeep = new ArrayList<>();

        Iterator<ItemStack> it = event.getDrops().iterator();
        while (it.hasNext()) {
            ItemStack drop = it.next();
            if (isWaystoneItem(drop)) {
                toKeep.add(drop.clone());
                it.remove();
            }
        }

        if (!toKeep.isEmpty()) {
            savedWaystones.put(player.getUniqueId(), toKeep);
        }
    }

    @EventHandler
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        List<ItemStack> toReturn = savedWaystones.remove(player.getUniqueId());
        if (toReturn == null || toReturn.isEmpty()) return;

        Bukkit.getScheduler().runTask(plugin, () -> {
            for (ItemStack item : toReturn) {
                Map<Integer, ItemStack> overflow = player.getInventory().addItem(item);
                for (ItemStack rem : overflow.values()) {
                    player.getWorld().dropItemNaturally(player.getLocation(), rem);
                }
            }
            player.sendMessage("§dWaystone kamu tetap tersimpan di inventory!");
        });
    }
}
