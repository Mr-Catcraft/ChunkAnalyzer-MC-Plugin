package dev.mrcatcraft;

import org.bukkit.*;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.EntityTeleportEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

public class ChunkAnalyzer extends JavaPlugin implements Listener, TabCompleter {

    private static final NamespacedKey CHUNK_KEY = new NamespacedKey("chunkanalyzer", "chunk_data");
    private static final NamespacedKey WORLD_FILTER_KEY = new NamespacedKey("chunkanalyzer", "world_filter");
    private static final int BUKKIT_BATCH_SIZE = 5;
    private static final int PAPER_BATCH_SIZE = 12;
    private static final long SCAN_COOLDOWN_MS = 30_000L;
    private static final EnumSet<Material> REDSTONE_MATERIALS = EnumSet.of(
            Material.REDSTONE_WIRE,
            Material.REDSTONE_TORCH,
            Material.REDSTONE_WALL_TORCH,
            Material.REPEATER,
            Material.COMPARATOR,
            Material.LEVER,
            Material.STONE_BUTTON,
            Material.OAK_BUTTON,
            Material.SPRUCE_BUTTON,
            Material.BIRCH_BUTTON,
            Material.JUNGLE_BUTTON,
            Material.ACACIA_BUTTON,
            Material.DARK_OAK_BUTTON,
            Material.OBSERVER,
            Material.PISTON,
            Material.STICKY_PISTON,
            Material.TARGET,
            Material.TRIPWIRE_HOOK,
            Material.DAYLIGHT_DETECTOR,
            Material.REDSTONE_BLOCK,
            Material.DISPENSER,
            Material.DROPPER
    );
    private static final EnumSet<Material> UPDATABLE_MATERIALS = EnumSet.of(
            Material.FARMLAND,
            Material.BUBBLE_COLUMN,
            Material.FIRE,
            Material.SOUL_FIRE,
            Material.END_PORTAL,
            Material.NETHER_PORTAL,
            Material.COMPOSTER,
            Material.RESPAWN_ANCHOR,
            Material.CAULDRON
    );
    private static final EnumSet<Material> LIGHT_SOURCE_MATERIALS = EnumSet.of(
            Material.REDSTONE_LAMP,
            Material.SEA_LANTERN,
            Material.GLOWSTONE,
            Material.TORCH,
            Material.WALL_TORCH,
            Material.SOUL_TORCH,
            Material.SOUL_WALL_TORCH,
            Material.LANTERN,
            Material.SEA_PICKLE,
            Material.CAMPFIRE,
            Material.SOUL_CAMPFIRE
    );
    private static final EnumSet<Material> SCAN_MATERIALS = EnumSet.noneOf(Material.class);

    static {
        SCAN_MATERIALS.add(Material.HOPPER);
        SCAN_MATERIALS.addAll(REDSTONE_MATERIALS);
        SCAN_MATERIALS.addAll(UPDATABLE_MATERIALS);
        SCAN_MATERIALS.addAll(LIGHT_SOURCE_MATERIALS);
    }

    private final Queue<Chunk> scanQueue = new ConcurrentLinkedQueue<>();
    private final Map<ChunkCoord, Long> lastScanTimes = new ConcurrentHashMap<>();
    private final Map<UUID, ChunkCoord> entityLocations = new ConcurrentHashMap<>();
    private final Map<UUID, EntityType> entityTypes = new ConcurrentHashMap<>();
    private FileConfiguration config;
    private String language;
    private boolean showGreenChunks;
    private boolean deepAnalyze;
    private boolean paperOrFork;
    private ChunkDataCache chunkCache;
    private BukkitTask scanTask;

    @Override
    public void onEnable() {
        this.paperOrFork = detectPaperOrFork();
        saveDefaultConfig();
        reloadConfiguration();
        getServer().getPluginManager().registerEvents(this, this);

        chunkCache = new ChunkDataCache(this);
        chunkCache.loadCache();

        initializeExistingEntities();
        startBackgroundScanner();

        PluginCommand command = Objects.requireNonNull(getCommand("ca"));
        command.setExecutor((sender, cmd, label, args) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(getMessage("player_only"));
                return true;
            }
            if (!player.hasPermission("chunkanalyzer.use") && !player.hasPermission("chunkanalyzer.menu")) {
                player.sendMessage(getMessage("no_permission"));
                return true;
            }
            if (args.length == 0 || !args[0].equalsIgnoreCase("menu")) {
                sender.sendMessage(getMessage("usage"));
                return true;
            }
            openChunkMenu(player, 0, player.getWorld());
            return true;
        });
        command.setTabCompleter(this);

        getLogger().info("ChunkAnalyzer v1.1.0 enabled (" + (paperOrFork ? "Paper/Purpur async mode" : "Bukkit/Spigot sync mode") + ")");
    }

    private boolean detectPaperOrFork() {
        return hasClass("io.papermc.paper.configuration.Configuration") || hasClass("com.destroystokyo.paper.PaperConfig") || hasClass("org.purpurmc.purpur.PurpurConfig");
    }

    private boolean hasClass(String className) {
        try {
            Class.forName(className, false, getClass().getClassLoader());
            return true;
        } catch (ClassNotFoundException ignored) {
            return false;
        }
    }

    private void initializeExistingEntities() {
        for (World world : Bukkit.getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) {
                for (Entity entity : chunk.getEntities()) {
                    trackEntity(entity);
                }
            }
        }
    }

    private void trackEntity(Entity entity) {
        entityTypes.put(entity.getUniqueId(), entity.getType());
        updateEntityLocation(entity);
    }

    private void untrackEntity(Entity entity) {
        UUID uuid = entity.getUniqueId();
        ChunkCoord oldLocation = entityLocations.remove(uuid);
        entityTypes.remove(uuid);

        if (oldLocation != null) {
            updateChunkEntityCount(
                    oldLocation.world(),
                    oldLocation.x(),
                    oldLocation.z(),
                    -1,
                    (entity instanceof Player) ? -1 : 0,
                    (entity instanceof ArmorStand) ? -1 : 0
            );
        }
    }

    private void updateEntityLocation(Entity entity) {
        Location loc = entity.getLocation();
        World world = loc.getWorld();
        if (world == null) return;

        ChunkCoord newLocation = new ChunkCoord(
                world.getName(),
                loc.getBlockX() >> 4,
                loc.getBlockZ() >> 4
        );

        ChunkCoord oldLocation = entityLocations.put(entity.getUniqueId(), newLocation);

        int playerDelta = (entity instanceof Player) ? 1 : 0;
        int armorDelta = (entity instanceof ArmorStand) ? 1 : 0;

        if (oldLocation != null && !oldLocation.equals(newLocation)) {
            updateChunkEntityCount(
                    oldLocation.world(),
                    oldLocation.x(),
                    oldLocation.z(),
                    -1,
                    -playerDelta,
                    -armorDelta
            );
        }

        if (oldLocation == null || !oldLocation.equals(newLocation)) {
            updateChunkEntityCount(
                    newLocation.world(),
                    newLocation.x(),
                    newLocation.z(),
                    1,
                    playerDelta,
                    armorDelta
            );
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntitySpawn(EntitySpawnEvent event) {
        trackEntity(event.getEntity());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDeath(EntityDeathEvent event) {
        untrackEntity(event.getEntity());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityTeleport(EntityTeleportEvent event) {
        if (event.getTo() == null || event.getFrom().getWorld() == null || event.getTo().getWorld() == null) return;
        ChunkCoord from = new ChunkCoord(event.getFrom().getWorld().getName(), event.getFrom().getBlockX() >> 4, event.getFrom().getBlockZ() >> 4);
        ChunkCoord to = new ChunkCoord(event.getTo().getWorld().getName(), event.getTo().getBlockX() >> 4, event.getTo().getBlockZ() >> 4);
        if (!from.equals(to)) {
            updateEntityLocation(event.getEntity());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        if (event.getTo() == null || event.getFrom().getWorld() == null || event.getTo().getWorld() == null) return;
        ChunkCoord from = new ChunkCoord(event.getFrom().getWorld().getName(), event.getFrom().getBlockX() >> 4, event.getFrom().getBlockZ() >> 4);
        ChunkCoord to = new ChunkCoord(event.getTo().getWorld().getName(), event.getTo().getBlockX() >> 4, event.getTo().getBlockZ() >> 4);
        if (!from.equals(to)) {
            updateEntityLocation(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityPortal(EntityPortalEvent event) {
        Entity entity = event.getEntity();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (entity.isValid()) {
                updateEntityLocation(entity);
            }
        }, 2L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        for (Entity entity : event.getChunk().getEntities()) {
            if (!entityLocations.containsKey(entity.getUniqueId())) {
                trackEntity(entity);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        Chunk chunk = event.getChunk();
        lastScanTimes.remove(ChunkCoord.of(chunk));
        for (Entity entity : chunk.getEntities()) {
            if (entityLocations.containsKey(entity.getUniqueId())) {
                untrackEntity(entity);
            }
        }
    }

    private void updateChunkEntityCount(String worldName, int chunkX, int chunkZ, int entityDelta, int playerDelta, int armorStandDelta) {
        ChunkDataCache.MutableChunkData data = chunkCache.getOrCreateMutableChunkData(worldName, chunkX, chunkZ);
        data.entityCount = Math.max(0, data.entityCount + entityDelta);
        data.playerCount = Math.max(0, data.playerCount + playerDelta);
        data.armorStandCount = Math.max(0, data.armorStandCount + armorStandDelta);

        recalculateMetrics(data, deepAnalyze);
    }

    private void recalculateMetrics(ChunkDataCache.MutableChunkData data, boolean includeDeep) {
        data.isLagMachine = data.entityCount > 500 || data.armorStandCount > 50 || data.redstoneCount > 100 || data.hopperCount > 20;

        int score = data.playerCount * 20 + (data.entityCount - data.playerCount) + data.tileEntityCount * 10 + data.armorStandCount * 2;

        if (includeDeep) {
            score += data.redstoneCount * 3 + data.hopperCount * 5 + data.updatableCount * 2 + data.lightSources;
        }
        data.score = score;
    }

    private void reloadConfiguration() {
        reloadConfig();
        config = getConfig();
        language = config.getString("language", "en");
        showGreenChunks = config.getBoolean("show-green-chunks", false);
        deepAnalyze = config.getBoolean("deep-analyze", true);
    }

    private void startBackgroundScanner() {
        scanTask = new BukkitRunnable() {
            @Override
            public void run() {
                if (scanQueue.isEmpty()) {
                    repopulateScanQueue();
                }

                int processed = 0;
                while (processed < (paperOrFork ? PAPER_BATCH_SIZE : BUKKIT_BATCH_SIZE)) {
                    Chunk chunk = scanQueue.poll();
                    if (chunk == null) break;
                    if (chunk.isLoaded()) {
                        scanChunk(chunk);
                        processed++;
                    }
                }
            }
        }.runTaskTimer(this, 100L, 20L);
    }

    private void repopulateScanQueue() {
        long now = System.currentTimeMillis();
        for (World world : Bukkit.getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) {
                ChunkCoord coord = ChunkCoord.of(chunk);
                Long lastScan = lastScanTimes.get(coord);
                if (lastScan == null || now - lastScan > SCAN_COOLDOWN_MS) {
                    scanQueue.add(chunk);
                }
            }
        }
    }

    private void scanChunk(Chunk chunk) {
        ChunkCoord coord = ChunkCoord.of(chunk);
        lastScanTimes.put(coord, System.currentTimeMillis());

        ChunkDataCache.MutableChunkData cachedData = chunkCache.getMutableChunkData(coord.world(), coord.x(), coord.z());

        boolean needsDeepScan = deepAnalyze && (cachedData == null || cachedData.score > 100 || cachedData.isLagMachine);

        Entity[] entities = chunk.getEntities();
        int totalEntities = entities.length;
        int players = 0;
        int armorStands = 0;
        for (Entity entity : entities) {
            if (entity instanceof Player) {
                players++;
            } else if (entity instanceof ArmorStand) {
                armorStands++;
            }
        }
        int tileEntities = chunk.getTileEntities().length;

        if (!needsDeepScan) {
            ChunkData data = new ChunkData(
                    chunk.getWorld(), coord.x(), coord.z(),
                    totalEntities, players, tileEntities, armorStands,
                    0, 0, 0, 0, false
            );
            chunkCache.updateChunkData(data);
            return;
        }

        World world = chunk.getWorld();
        int minY = world.getMinHeight();
        int maxY = world.getMaxHeight();
        ChunkSnapshot snapshot = chunk.getChunkSnapshot(false, false, false);

        if (paperOrFork) {
            int finalPlayers = players;
            int finalArmorStands = armorStands;

            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                BlockScanResult blocks = scanSnapshotBlocks(snapshot, minY, maxY);
                ChunkData data = new ChunkData(
                        world, coord.x(), coord.z(),
                        totalEntities, finalPlayers, tileEntities, finalArmorStands,
                        blocks.redstone(), blocks.hoppers(), blocks.updatable(), blocks.lights(),
                        true
                );
                chunkCache.updateChunkData(data);
            });
        } else {
            BlockScanResult blocks = scanSnapshotBlocks(snapshot, minY, maxY);
            ChunkData data = new ChunkData(
                    world, coord.x(), coord.z(),
                    totalEntities, players, tileEntities, armorStands,
                    blocks.redstone(), blocks.hoppers(), blocks.updatable(), blocks.lights(),
                    true
            );
            chunkCache.updateChunkData(data);
        }
    }

    private BlockScanResult scanSnapshotBlocks(ChunkSnapshot snapshot, int minY, int maxY) {
        int rsCount = 0;
        int hCount = 0;
        int updCount = 0;
        int lightCount = 0;

        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                for (int y = minY; y < maxY; y++) {
                    BlockData blockData = snapshot.getBlockData(x, y, z);
                    Material type = blockData.getMaterial();

                    if (!SCAN_MATERIALS.contains(type)) continue;

                    if (REDSTONE_MATERIALS.contains(type)) {
                        rsCount++;
                    }
                    if (type == Material.HOPPER) {
                        hCount++;
                    }
                    if (UPDATABLE_MATERIALS.contains(type)) {
                        updCount++;
                    }
                    if (LIGHT_SOURCE_MATERIALS.contains(type)) {
                        lightCount++;
                    }
                }
            }
        }
        return new BlockScanResult(rsCount, hCount, updCount, lightCount);
    }

    @Override
    public void onDisable() {
        if (scanTask != null && !scanTask.isCancelled()) {
            scanTask.cancel();
        }
        scanQueue.clear();
        chunkCache.saveCache();
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return Collections.singletonList("menu");
        }
        return Collections.emptyList();
    }

    private void openChunkMenu(Player player, int page, World worldFilter) {
        List<ChunkData> chunks = analyzeChunks(worldFilter);
        int totalPages = chunks.isEmpty() ? 1 : (int) Math.ceil(chunks.size() / 45.0);
        page = Math.max(0, Math.min(page, totalPages - 1));

        String title = getMessage("menu_title", page + 1);
        MenuHolder holder = new MenuHolder(page, worldFilter);
        Inventory inv = Bukkit.createInventory(holder, 54, title);
        holder.setInventory(inv);

        int start = page * 45;
        int end = Math.min(start + 45, chunks.size());

        for (int i = start; i < end; i++) {
            inv.setItem(i - start, createChunkItem(chunks.get(i)));
        }

        if (page > 0) {
            ItemStack prev = new ItemStack(Material.ARROW);
            ItemMeta prevMeta = prev.getItemMeta();
            if (prevMeta != null) {
                prevMeta.setDisplayName(ChatColor.GREEN + getMessage("button_previous"));
                prev.setItemMeta(prevMeta);
                inv.setItem(45, prev);
            }
        }

        createWorldButton(inv, 47, Material.GRASS_BLOCK, getMessage("world_overworld"), World.Environment.NORMAL, worldFilter);
        createWorldButton(inv, 48, Material.NETHERRACK, getMessage("world_nether"), World.Environment.NETHER, worldFilter);
        createWorldButton(inv, 49, Material.END_STONE, getMessage("world_the_end"), World.Environment.THE_END, worldFilter);

        if (page < totalPages - 1) {
            ItemStack next = new ItemStack(Material.ARROW);
            ItemMeta nextMeta = next.getItemMeta();
            if (nextMeta != null) {
                nextMeta.setDisplayName(ChatColor.GREEN + getMessage("button_next"));
                next.setItemMeta(nextMeta);
                inv.setItem(53, next);
            }
        }

        player.openInventory(inv);
    }

    private void createWorldButton(Inventory inv, int slot, Material material, String worldName, World.Environment env, World currentFilter) {
        ItemStack button = new ItemStack(material);
        ItemMeta meta = button.getItemMeta();
        if (meta == null) return;

        meta.setDisplayName(ChatColor.WHITE + worldName);

        if (currentFilter != null && currentFilter.getEnvironment() == env) {
            meta.setLore(Collections.singletonList(ChatColor.GOLD + getMessage("button_current_world")));
        }

        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        pdc.set(WORLD_FILTER_KEY, PersistentDataType.STRING, env.name());

        button.setItemMeta(meta);
        inv.setItem(slot, button);
    }

    private List<ChunkData> analyzeChunks(World worldFilter) {
        List<ChunkData> chunks = new ArrayList<>();
        for (World world : Bukkit.getWorlds()) {
            if (worldFilter != null && !world.equals(worldFilter)) continue;
            String worldName = world.getName();

            for (Chunk chunk : world.getLoadedChunks()) {
                ChunkDataCache.CachedChunkData cachedData = chunkCache.getCachedChunkData(worldName, chunk.getX(), chunk.getZ());
                if (cachedData == null) continue;

                ChunkData data = new ChunkData(chunk, cachedData);
                if (data.isLagMachine() || data.getScore() > 50 || showGreenChunks) {
                    chunks.add(data);
                }
            }
        }

        chunks.sort((a, b) -> {
            if (a.isLagMachine() != b.isLagMachine()) {
                return Boolean.compare(b.isLagMachine(), a.isLagMachine());
            }
            return Integer.compare(b.getScore(), a.getScore());
        });

        return chunks;
    }

    private ItemStack createChunkItem(ChunkData data) {
        Material material;
        if (data.isLagMachine()) {
            material = Material.MAGMA_BLOCK;
        } else if (data.getScore() > 500) {
            material = Material.RED_WOOL;
        } else if (data.getScore() > 200) {
            material = Material.ORANGE_WOOL;
        } else if (data.getScore() > 50) {
            material = Material.YELLOW_WOOL;
        } else {
            material = Material.GREEN_WOOL;
        }

        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return item;

        meta.setDisplayName(ChatColor.WHITE + getMessage("chunk_info", data.chunkX, data.chunkZ));

        List<String> lore = new ArrayList<>(14);
        lore.add(ChatColor.GRAY + getMessage("world", data.world.getName()));
        lore.add(ChatColor.GRAY + getMessage("coordinates", data.centerX, data.centerZ));
        lore.add(ChatColor.GRAY + getMessage("entities", data.entityCount));
        lore.add(ChatColor.GRAY + getMessage("players", data.playerCount));
        lore.add(ChatColor.GRAY + getMessage("tile_entities", data.tileEntityCount));
        lore.add(ChatColor.GRAY + getMessage("armor_stands", data.armorStandCount));

        if (deepAnalyze) {
            lore.add(ChatColor.GRAY + getMessage("redstone_blocks", data.redstoneCount));
            lore.add(ChatColor.GRAY + getMessage("hoppers", data.hopperCount));
            lore.add(ChatColor.GRAY + getMessage("updatable_blocks", data.updatableCount));
            lore.add(ChatColor.GRAY + getMessage("light_sources", data.lightSources));
        }

        lore.add(ChatColor.GOLD + getMessage("load_score", data.getScore()));
        if (data.isLagMachine()) {
            lore.add(ChatColor.RED + getMessage("lag_machine_warning", data.chunkX, data.chunkZ));
        }
        lore.add("");
        lore.add(ChatColor.YELLOW + getMessage("click_to_teleport"));
        meta.setLore(lore);

        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        pdc.set(CHUNK_KEY, PersistentDataType.STRING,
                data.world.getName() + ";" + data.chunkX + ";" + data.chunkZ);

        item.setItemMeta(meta);
        return item;
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        InventoryHolder holder = event.getInventory().getHolder();
        if (!(holder instanceof MenuHolder menuHolder)) return;

        event.setCancelled(true);
        ItemStack item = event.getCurrentItem();
        if (item == null || !item.hasItemMeta()) return;

        if (!(event.getWhoClicked() instanceof Player player)) return;
        int slot = event.getRawSlot();
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return;

        if (slot == 45 && item.getType() == Material.ARROW) {
            openChunkMenu(player, menuHolder.page() - 1, menuHolder.worldFilter());
        } else if (slot == 53 && item.getType() == Material.ARROW) {
            openChunkMenu(player, menuHolder.page() + 1, menuHolder.worldFilter());
        } else if (slot == 47 || slot == 48 || slot == 49) {
            PersistentDataContainer pdc = meta.getPersistentDataContainer();
            String envName = pdc.get(WORLD_FILTER_KEY, PersistentDataType.STRING);
            if (envName != null) {
                try {
                    World.Environment env = World.Environment.valueOf(envName);
                    World world = null;
                    for (World w : Bukkit.getWorlds()) {
                        if (w.getEnvironment() == env) {
                            world = w;
                            break;
                        }
                    }
                    openChunkMenu(player, 0, world);
                } catch (IllegalArgumentException ignored) {
                }
            }
        } else if (slot < 45) {
            PersistentDataContainer pdc = meta.getPersistentDataContainer();
            String data = pdc.get(CHUNK_KEY, PersistentDataType.STRING);
            if (data != null) {
                String[] parts = data.split(";", 3);
                if (parts.length == 3) {
                    World world = Bukkit.getWorld(parts[0]);
                    if (world != null) {
                        int chunkX = Integer.parseInt(parts[1]);
                        int chunkZ = Integer.parseInt(parts[2]);
                        teleportToChunk(player, world, chunkX, chunkZ);
                        player.sendMessage(ChatColor.GREEN + getMessage("teleport", chunkX, chunkZ));
                    }
                }
            }
        }
    }

    private void teleportToChunk(Player player, World world, int chunkX, int chunkZ) {
        int x = (chunkX << 4) + 8;
        int z = (chunkZ << 4) + 8;
        int y = world.getHighestBlockYAt(x, z) + 1;
        player.teleport(new Location(world, x, y, z));
    }

    private String getMessage(String key, Object... args) {
        String path = "messages." + language + "." + key;
        String message = config.getString(path);

        if (message == null) {
            message = config.getString("messages.en." + key);
            if (message == null) {
                getLogger().warning("Missing translation key: " + key);
                return "[" + key + "]";
            }
        }

        if (args.length == 0) {
            return message;
        }
        try {
            return String.format(message, args);
        } catch (Exception e) {
            return message;
        }
    }

    private static final class MenuHolder implements InventoryHolder {
        private final int page;
        private final World worldFilter;
        private Inventory inventory;

        private MenuHolder(int page, World worldFilter) {
            this.page = page;
            this.worldFilter = worldFilter;
        }

        private int page() {
            return page;
        }

        private World worldFilter() {
            return worldFilter;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }

        private void setInventory(Inventory inventory) {
            this.inventory = inventory;
        }
    }

    private record ChunkCoord(String world, int x, int z) {
        private static ChunkCoord of(Chunk chunk) {
            return new ChunkCoord(chunk.getWorld().getName(), chunk.getX(), chunk.getZ());
        }
    }

    private record BlockScanResult(int redstone, int hoppers, int updatable, int lights) {
    }

    private static class ChunkData {
        private final World world;
        private final int chunkX;
        private final int chunkZ;
        private final int entityCount;
        private final int playerCount;
        private final int tileEntityCount;
        private final int armorStandCount;
        private final int centerX;
        private final int centerZ;
        private final boolean isLagMachine;
        private final int redstoneCount;
        private final int hopperCount;
        private final int updatableCount;
        private final int lightSources;
        private final int score;

        public ChunkData(World world, int chunkX, int chunkZ,
                         int entityCount, int playerCount, int tileEntityCount, int armorStandCount,
                         int redstoneCount, int hopperCount, int updatableCount, int lightSources,
                         boolean deepAnalyze) {
            this.world = world;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.centerX = (chunkX << 4) + 8;
            this.centerZ = (chunkZ << 4) + 8;

            this.entityCount = entityCount;
            this.playerCount = playerCount;
            this.tileEntityCount = tileEntityCount;
            this.armorStandCount = armorStandCount;
            this.redstoneCount = redstoneCount;
            this.hopperCount = hopperCount;
            this.updatableCount = updatableCount;
            this.lightSources = lightSources;

            this.isLagMachine = entityCount > 500
                    || armorStandCount > 50
                    || redstoneCount > 100
                    || hopperCount > 20;

            int calculated = playerCount * 20
                    + (entityCount - playerCount)
                    + tileEntityCount * 10
                    + armorStandCount * 2;

            if (deepAnalyze) {
                calculated += redstoneCount * 3
                        + hopperCount * 5
                        + updatableCount * 2
                        + lightSources;
            }
            this.score = calculated;
        }

        public ChunkData(Chunk chunk, ChunkDataCache.CachedChunkData cachedData) {
            this.world = chunk.getWorld();
            this.chunkX = chunk.getX();
            this.chunkZ = chunk.getZ();
            this.centerX = (chunkX << 4) + 8;
            this.centerZ = (chunkZ << 4) + 8;

            this.entityCount = cachedData.entityCount();
            this.playerCount = cachedData.playerCount();
            this.tileEntityCount = cachedData.tileEntityCount();
            this.armorStandCount = cachedData.armorStandCount();
            this.redstoneCount = cachedData.redstoneCount();
            this.hopperCount = cachedData.hopperCount();
            this.updatableCount = cachedData.updatableCount();
            this.lightSources = cachedData.lightSources();
            this.score = cachedData.score();
            this.isLagMachine = cachedData.isLagMachine();
        }

        public int getScore() {
            return score;
        }

        public boolean isLagMachine() {
            return isLagMachine;
        }
    }

    private static class ChunkDataCache {
        private final ChunkAnalyzer plugin;
        private final Map<String, Map<String, MutableChunkData>> cache = new ConcurrentHashMap<>();

        public ChunkDataCache(ChunkAnalyzer plugin) {
            this.plugin = plugin;
        }

        public void loadCache() {
            File cacheFile = new File(plugin.getDataFolder(), "cache.yml");
            if (!cacheFile.exists()) {
                return;
            }
            YamlConfiguration config = YamlConfiguration.loadConfiguration(cacheFile);
            for (String worldName : config.getKeys(false)) {
                ConfigurationSection worldSection = config.getConfigurationSection(worldName);
                if (worldSection == null) continue;
                Map<String, MutableChunkData> worldCache = new ConcurrentHashMap<>();
                cache.put(worldName, worldCache);

                for (String chunkKey : worldSection.getKeys(false)) {
                    ConfigurationSection chunkSection = worldSection.getConfigurationSection(chunkKey);
                    if (chunkSection == null) continue;

                    MutableChunkData data = new MutableChunkData();
                    data.entityCount = chunkSection.getInt("entityCount");
                    data.playerCount = chunkSection.getInt("playerCount");
                    data.tileEntityCount = chunkSection.getInt("tileEntityCount");
                    data.armorStandCount = chunkSection.getInt("armorStandCount");
                    data.redstoneCount = chunkSection.getInt("redstoneCount", 0);
                    data.hopperCount = chunkSection.getInt("hopperCount", 0);
                    data.updatableCount = chunkSection.getInt("updatableCount", 0);
                    data.lightSources = chunkSection.getInt("lightSources", 0);
                    data.score = chunkSection.getInt("score");
                    data.isLagMachine = chunkSection.getBoolean("isLagMachine");

                    worldCache.put(chunkKey, data);
                }
            }
        }

        public void saveCache() {
            YamlConfiguration config = new YamlConfiguration();
            for (Map.Entry<String, Map<String, MutableChunkData>> worldEntry : cache.entrySet()) {
                String worldName = worldEntry.getKey();
                for (Map.Entry<String, MutableChunkData> chunkEntry : worldEntry.getValue().entrySet()) {
                    MutableChunkData data = chunkEntry.getValue();
                    String path = worldName + "." + chunkEntry.getKey();
                    config.set(path + ".entityCount", data.entityCount);
                    config.set(path + ".playerCount", data.playerCount);
                    config.set(path + ".tileEntityCount", data.tileEntityCount);
                    config.set(path + ".armorStandCount", data.armorStandCount);
                    config.set(path + ".redstoneCount", data.redstoneCount);
                    config.set(path + ".hopperCount", data.hopperCount);
                    config.set(path + ".updatableCount", data.updatableCount);
                    config.set(path + ".lightSources", data.lightSources);
                    config.set(path + ".score", data.score);
                    config.set(path + ".isLagMachine", data.isLagMachine);
                }
            }
            try {
                config.save(new File(plugin.getDataFolder(), "cache.yml"));
            } catch (IOException e) {
                plugin.getLogger().severe("Could not save cache to disk: " + e.getMessage());
            }
        }

        public MutableChunkData getMutableChunkData(String worldName, int x, int z) {
            Map<String, MutableChunkData> worldCache = cache.get(worldName);
            if (worldCache == null) {
                return null;
            }
            return worldCache.get(x + "," + z);
        }

        public MutableChunkData getOrCreateMutableChunkData(String worldName, int x, int z) {
            return cache
                    .computeIfAbsent(worldName, k -> new ConcurrentHashMap<>())
                    .computeIfAbsent(x + "," + z, k -> new MutableChunkData());
        }

        public CachedChunkData getCachedChunkData(String worldName, int x, int z) {
            MutableChunkData data = getMutableChunkData(worldName, x, z);
            return data != null ? data.toImmutable() : null;
        }

        public void updateChunkData(ChunkData data) {
            String worldName = data.world.getName();
            String key = data.chunkX + "," + data.chunkZ;

            MutableChunkData mutableData = new MutableChunkData();
            mutableData.entityCount = data.entityCount;
            mutableData.playerCount = data.playerCount;
            mutableData.tileEntityCount = data.tileEntityCount;
            mutableData.armorStandCount = data.armorStandCount;
            mutableData.redstoneCount = data.redstoneCount;
            mutableData.hopperCount = data.hopperCount;
            mutableData.updatableCount = data.updatableCount;
            mutableData.lightSources = data.lightSources;
            mutableData.score = data.score;
            mutableData.isLagMachine = data.isLagMachine;

            cache.computeIfAbsent(worldName, k -> new ConcurrentHashMap<>()).put(key, mutableData);
        }

        public record CachedChunkData(
                int entityCount, int playerCount, int tileEntityCount, int armorStandCount,
                int redstoneCount, int hopperCount, int updatableCount, int lightSources,
                int score, boolean isLagMachine
        ) {
        }

        private static class MutableChunkData {
            int entityCount;
            int playerCount;
            int tileEntityCount;
            int armorStandCount;
            int redstoneCount;
            int hopperCount;
            int updatableCount;
            int lightSources;
            int score;
            boolean isLagMachine;

            CachedChunkData toImmutable() {
                return new CachedChunkData(
                        entityCount, playerCount, tileEntityCount, armorStandCount,
                        redstoneCount, hopperCount, updatableCount, lightSources,
                        score, isLagMachine
                );
            }
        }
    }
}