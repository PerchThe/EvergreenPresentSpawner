package evergreen;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;

public class SpawnerManager {

    private static final int GENERATED_CHUNK_PROBES_PER_ATTEMPT = 16;

    private final EvergreenPresentSpawner plugin;
    private final NamespacedKey hologramKey;
    private final PresentRegistry registry;
    private final Map<UUID, BukkitTask> decayTasks = new ConcurrentHashMap<>();
    private final Random random = new Random();
    private BukkitTask currentTask;
    private volatile boolean shuttingDown = false;

    public SpawnerManager(EvergreenPresentSpawner plugin) {
        this.plugin = plugin;
        this.hologramKey = new NamespacedKey(plugin, "hologram_id");
        this.registry = new PresentRegistry(plugin);
    }

    public NamespacedKey getHologramKey() {
        return hologramKey;
    }

    /**
     * Loads persisted presents, cleans up expired presents & orphaned holograms,
     * restores holograms and decay timers for active presents, and resumes any pending unloaded removals.
     */
    public void initialize() {
        shuttingDown = false;
        registry.load();

        long now = System.currentTimeMillis();
        boolean registryModified = false;

        for (PresentRegistry.PresentEntry entry : registry.getAllPresents()) {
            // Check if already expired while server was offline
            if (entry.expiresAtMs() > 0L && entry.expiresAtMs() <= now) {
                registry.removePresent(entry.entityId());
                removeEntityOrQueueAsync(entry.entityId(), entry.hologramId(), entry.worldName(),
                        entry.getChunkX(), entry.getChunkZ(), false);
                registryModified = true;
                plugin.getLogger().info("[SpawnerManager] Cleaned up expired present " + entry.entityId()
                        + " in region '" + entry.region() + "' on startup.");
                continue;
            }

            // If its chunk and entities are already loaded and the entity no longer exists, prune it
            World world = Bukkit.getWorld(entry.worldName());
            if (world != null && world.isChunkLoaded(entry.getChunkX(), entry.getChunkZ())) {
                Chunk chunk = world.getChunkAt(entry.getChunkX(), entry.getChunkZ());
                if (chunk.isEntitiesLoaded() && Bukkit.getEntity(entry.entityId()) == null) {
                    registry.removePresent(entry.entityId());
                    HologramHelper.removeHologram(entry.hologramId(), plugin.getLogger());
                    registryModified = true;
                    plugin.getLogger().info("[SpawnerManager] Pruned missing present " + entry.entityId() + " on startup.");
                    continue;
                }
            }

            // Ensure hologram exists for active present
            Location surfaceLoc = entry.toSurfaceLocation();
            if (surfaceLoc != null && entry.hologramId() != null && !entry.hologramId().isEmpty()) {
                createHologram(entry.hologramId(), surfaceLoc);
            }

            // Schedule remaining decay timer if applicable
            if (entry.expiresAtMs() > now) {
                scheduleDecayTask(entry);
            }
        }

        if (registryModified) {
            registry.save();
        }

        // Remove any orphaned evergreen_* holograms not belonging to active tracked presents
        int removedOrphans = HologramHelper.cleanupOrphanedHolograms(registry.getActiveHologramIds(), plugin.getLogger());
        if (removedOrphans > 0) {
            plugin.getLogger().info("[SpawnerManager] Cleaned up " + removedOrphans + " orphaned hologram(s) on startup.");
        }

        // Process any pending unloaded-chunk removals persisted from a previous run
        for (PresentRegistry.PendingRemoval pending : registry.getAllPendingRemovals()) {
            removeEntityOrQueueAsync(pending.entityId(), pending.hologramId(), pending.worldName(),
                    pending.chunkX(), pending.chunkZ(), false);
        }
    }

    public void startSpawnTimer() {
        scheduleNextSpawn();
    }

    public void restartSpawnTimer() {
        cancelTimer();
        scheduleNextSpawn();
    }

    private void scheduleNextSpawn() {
        long minSec = plugin.getConfig().getLong("spawn-timer.min-seconds", 3600);
        long maxSec = plugin.getConfig().getLong("spawn-timer.max-seconds", 7200);

        if (minSec <= 0 || maxSec <= 0 || minSec > maxSec) {
            plugin.getLogger().severe("[SpawnerManager] Invalid spawn-timer configuration! Falling back to 3600s - 7200s.");
            minSec = 3600;
            maxSec = 7200;
        }

        long delaySeconds = ThreadLocalRandom.current().nextLong(minSec, maxSec + 1);
        long delayTicks = delaySeconds * 20L;

        currentTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (shuttingDown || !plugin.isEnabled()) {
                return;
            }
            spawnPresent();
            scheduleNextSpawn();
        }, delayTicks);
    }

    private record SpawnSearchContext(
            String regionKey,
            World world,
            int minX,
            int maxX,
            int minZ,
            int maxZ,
            boolean aboveSeaLevelOnly,
            int minYLevel,
            int maxYLevel,
            boolean requireOpenSky,
            int maxAttempts,
            double presentYOffset,
            Set<Material> blacklistedMaterials
    ) {
    }

    public void spawnPresent() {
        if (shuttingDown || !plugin.isEnabled()) {
            return;
        }

        try {
            ConfigurationSection regionsSec = plugin.getConfig().getConfigurationSection("regions");
            if (regionsSec == null || regionsSec.getKeys(false).isEmpty()) {
                plugin.getLogger().severe("[SpawnerManager] Failed to spawn present: No spawn regions found in config.yml!");
                return;
            }

            List<String> regionKeys = new ArrayList<>(regionsSec.getKeys(false));
            String selectedKey = regionKeys.get(random.nextInt(regionKeys.size()));
            ConfigurationSection region = regionsSec.getConfigurationSection(selectedKey);

            if (region == null) {
                plugin.getLogger().warning("[SpawnerManager] Region section '" + selectedKey + "' is null.");
                return;
            }

            String worldName = region.getString("world", "world");
            World world = Bukkit.getWorld(worldName);
            if (world == null) {
                plugin.getLogger().severe("[SpawnerManager] World '" + worldName + "' specified in region '" + selectedKey + "' does not exist or is not loaded!");
                return;
            }

            int x1 = region.getInt("x1");
            int z1 = region.getInt("z1");
            int x2 = region.getInt("x2");
            int z2 = region.getInt("z2");

            int minX = Math.min(x1, x2);
            int maxX = Math.max(x1, x2);
            int minZ = Math.min(z1, z2);
            int maxZ = Math.max(z1, z2);

            boolean aboveSeaLevelOnly = plugin.getConfig().getBoolean("restrictions.above-sea-level-only", true);
            int minYLevel = plugin.getConfig().getInt("restrictions.min-y-level", 63);
            int maxYLevel = plugin.getConfig().getInt("restrictions.max-y-level", world.getMaxHeight() - 1);
            boolean requireOpenSky = plugin.getConfig().getBoolean("restrictions.require-open-sky", true);
            int maxAttempts = Math.max(1, plugin.getConfig().getInt("restrictions.max-spawn-attempts", 25));
            double presentYOffset = plugin.getConfig().getDouble("present.y-offset", -0.65);
            Set<Material> blacklistedMaterials = loadBlacklistedMaterials();

            SpawnSearchContext ctx = new SpawnSearchContext(
                    selectedKey, world, minX, maxX, minZ, maxZ,
                    aboveSeaLevelOnly, minYLevel, maxYLevel,
                    requireOpenSky, maxAttempts, presentYOffset, blacklistedMaterials
            );

            attemptAsyncSpawn(ctx, 0);
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "[SpawnerManager] An unexpected error occurred while spawning a present!", e);
        }
    }

    private void attemptAsyncSpawn(SpawnSearchContext ctx, int startAttempt) {
        int attempt = startAttempt;
        while (attempt < ctx.maxAttempts()) {
            if (shuttingDown || !plugin.isEnabled()) {
                return;
            }

            int[] coords = pickGeneratedOrLoadedCandidate(ctx);
            if (coords == null) {
                plugin.getLogger().warning("[SpawnerManager] No loaded or generated chunks available in region '"
                        + ctx.regionKey() + "'; skipping spawn without generating new chunks.");
                return;
            }

            final int candidateX = coords[0];
            final int candidateZ = coords[1];
            final int chunkX = candidateX >> 4;
            final int chunkZ = candidateZ >> 4;

            // Fast path when chunk is already loaded: validate immediately without loading anything
            if (ctx.world().isChunkLoaded(chunkX, chunkZ)) {
                Integer targetY = findValidSurfaceY(
                        ctx.world(), candidateX, candidateZ,
                        ctx.aboveSeaLevelOnly(), ctx.minYLevel(), ctx.maxYLevel(),
                        ctx.requireOpenSky(), ctx.blacklistedMaterials()
                );
                if (targetY != null) {
                    finalizeSpawn(ctx, candidateX, targetY, candidateZ);
                    return;
                }
                attempt++;
                continue;
            }

            // Async path for already-generated unloaded chunks (never generates new chunks)
            final int nextAttempt = attempt + 1;
            ctx.world().getChunkAtAsync(chunkX, chunkZ, false).whenComplete((chunk, throwable) -> {
                Runnable continuation = () -> {
                    if (shuttingDown || !plugin.isEnabled()) {
                        return;
                    }
                    if (throwable != null) {
                        plugin.getLogger().log(Level.WARNING, "[SpawnerManager] Async chunk load error during spawn search.", throwable);
                        attemptAsyncSpawn(ctx, nextAttempt);
                        return;
                    }
                    if (chunk == null) {
                        attemptAsyncSpawn(ctx, nextAttempt);
                        return;
                    }
                    Integer targetY = findValidSurfaceY(
                            ctx.world(), candidateX, candidateZ,
                            ctx.aboveSeaLevelOnly(), ctx.minYLevel(), ctx.maxYLevel(),
                            ctx.requireOpenSky(), ctx.blacklistedMaterials()
                    );
                    if (targetY != null) {
                        finalizeSpawn(ctx, candidateX, targetY, candidateZ);
                    } else {
                        attemptAsyncSpawn(ctx, nextAttempt);
                    }
                };

                if (Bukkit.isPrimaryThread()) {
                    continuation.run();
                } else {
                    Bukkit.getScheduler().runTask(plugin, continuation);
                }
            });
            return;
        }

        plugin.getLogger().warning("[SpawnerManager] Could not find a valid spawn location in region '"
                + ctx.regionKey() + "' after " + ctx.maxAttempts() + " attempts.");
    }

    /**
     * Selects a random (x, z) inside the region whose chunk is already loaded or generated,
     * falling back to loaded chunks inside the region if random probes hit ungenerated terrain.
     */
    private int[] pickGeneratedOrLoadedCandidate(SpawnSearchContext ctx) {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        World world = ctx.world();

        for (int probe = 0; probe < GENERATED_CHUNK_PROBES_PER_ATTEMPT; probe++) {
            int candidateX = rng.nextInt(ctx.minX(), ctx.maxX() + 1);
            int candidateZ = rng.nextInt(ctx.minZ(), ctx.maxZ() + 1);
            int cx = candidateX >> 4;
            int cz = candidateZ >> 4;
            if (world.isChunkLoaded(cx, cz) || world.isChunkGenerated(cx, cz)) {
                return new int[]{candidateX, candidateZ};
            }
        }

        // Fallback: choose from currently loaded chunks intersecting the region bounds
        int minChunkX = ctx.minX() >> 4;
        int maxChunkX = ctx.maxX() >> 4;
        int minChunkZ = ctx.minZ() >> 4;
        int maxChunkZ = ctx.maxZ() >> 4;

        List<Chunk> regionLoadedChunks = new ArrayList<>();
        for (Chunk loaded : world.getLoadedChunks()) {
            int cx = loaded.getX();
            int cz = loaded.getZ();
            if (cx >= minChunkX && cx <= maxChunkX && cz >= minChunkZ && cz <= maxChunkZ) {
                regionLoadedChunks.add(loaded);
            }
        }

        if (regionLoadedChunks.isEmpty()) {
            return null;
        }

        Chunk chosen = regionLoadedChunks.get(rng.nextInt(regionLoadedChunks.size()));
        int lowX = Math.max(ctx.minX(), chosen.getX() << 4);
        int highX = Math.min(ctx.maxX(), (chosen.getX() << 4) + 15);
        int lowZ = Math.max(ctx.minZ(), chosen.getZ() << 4);
        int highZ = Math.min(ctx.maxZ(), (chosen.getZ() << 4) + 15);

        int candidateX = rng.nextInt(lowX, highX + 1);
        int candidateZ = rng.nextInt(lowZ, highZ + 1);
        return new int[]{candidateX, candidateZ};
    }

    /**
     * Finds the Y coordinate directly above the highest solid, non-leaf, non-liquid block
     * with air above, strictly respecting min/max Y bounds (never clamping into mid-air).
     */
    private Integer findValidSurfaceY(
            World world,
            int x,
            int z,
            boolean aboveSeaLevelOnly,
            int minYLevel,
            int maxYLevel,
            boolean requireOpenSky,
            Set<Material> blacklistedMaterials
    ) {
        int worldMinY = world.getMinHeight();
        int worldMaxY = world.getMaxHeight() - 1;
        int effectiveMinY = aboveSeaLevelOnly ? Math.max(worldMinY + 1, minYLevel) : (worldMinY + 1);
        int effectiveMaxY = Math.min(worldMaxY, maxYLevel);
        if (effectiveMinY > effectiveMaxY) {
            return null;
        }

        int topY = Math.min(world.getHighestBlockYAt(x, z), effectiveMaxY - 1);
        for (int y = topY; y >= worldMinY; y--) {
            Block candidate = world.getBlockAt(x, y, z);
            Material type = candidate.getType();

            if (type.isAir()) {
                continue;
            }

            if (candidate.isLiquid()) {
                return null;
            }

            if (Tag.LEAVES.isTagged(type)) {
                if (requireOpenSky) {
                    return null;
                }
                continue;
            }

            if (!type.isSolid() || candidate.isPassable()) {
                continue;
            }

            int targetY = y + 1;
            if (targetY < effectiveMinY || targetY > effectiveMaxY) {
                return null;
            }

            if (isBlacklisted(candidate, blacklistedMaterials)) {
                return null;
            }

            Block spawnBlock = world.getBlockAt(x, targetY, z);
            if (!spawnBlock.getType().isAir() || isBlacklisted(spawnBlock, blacklistedMaterials)) {
                return null;
            }

            if (requireOpenSky && !hasOpenSky(world, x, targetY + 1, z, blacklistedMaterials)) {
                return null;
            }

            return targetY;
        }

        return null;
    }

    private void finalizeSpawn(SpawnSearchContext ctx, int x, int targetY, int z) {
        if (shuttingDown || !plugin.isEnabled()) {
            return;
        }

        World world = ctx.world();
        Location surfaceLocation = new Location(world, x + 0.5, targetY, z + 0.5);
        Location entitySpawnLocation = new Location(world, x + 0.5, targetY + ctx.presentYOffset(), z + 0.5);

        String hologramId = HologramHelper.HOLOGRAM_PREFIX + UUID.randomUUID().toString().substring(0, 8);
        createHologram(hologramId, surfaceLocation);

        ArmorStand spawned = world.spawn(entitySpawnLocation, ArmorStand.class, armorStand -> {
            armorStand.setVisible(false);
            armorStand.setSmall(true);
            armorStand.setMarker(false);
            armorStand.setGravity(false);
            armorStand.setInvulnerable(true);

            ItemStack presentHead = createPresentHead();
            if (armorStand.getEquipment() != null) {
                armorStand.getEquipment().setHelmet(presentHead);
            }

            armorStand.getPersistentDataContainer().set(plugin.getPresentKey(), PersistentDataType.BYTE, (byte) 1);
            armorStand.getPersistentDataContainer().set(hologramKey, PersistentDataType.STRING, hologramId);
        });

        long now = System.currentTimeMillis();
        boolean decayEnabled = plugin.getConfig().getBoolean("decay-timer.enabled", true);
        long decaySeconds = plugin.getConfig().getLong("decay-timer.seconds", 1800);
        long expiresAtMs = (decayEnabled && decaySeconds > 0) ? (now + decaySeconds * 1000L) : 0L;

        PresentRegistry.PresentEntry entry = new PresentRegistry.PresentEntry(
                spawned.getUniqueId(),
                hologramId,
                ctx.regionKey(),
                world.getName(),
                surfaceLocation.getX(),
                surfaceLocation.getY(),
                surfaceLocation.getZ(),
                now,
                expiresAtMs
        );
        registry.addPresent(entry);

        if (expiresAtMs > 0L) {
            scheduleDecayTask(entry);
        }

        plugin.getLogger().info("[SpawnerManager] Present successfully spawned! Region: " + ctx.regionKey() +
                " | World: " + world.getName() +
                " | X: " + surfaceLocation.getBlockX() +
                " | Y: " + surfaceLocation.getBlockY() +
                " | Z: " + surfaceLocation.getBlockZ());

        Map<String, String> placeholders = new HashMap<>();
        placeholders.put("region", ctx.regionKey());
        Component announcement = plugin.getMessageManager().getMessage("spawn-announcement", placeholders);

        for (Player player : Bukkit.getOnlinePlayers()) {
            player.sendMessage(announcement);
        }
    }

    private void scheduleDecayTask(PresentRegistry.PresentEntry entry) {
        if (entry.expiresAtMs() <= 0L) {
            return;
        }
        cancelDecayTask(entry.entityId());

        long remainingMs = entry.expiresAtMs() - System.currentTimeMillis();
        long delayTicks = Math.max(1L, (remainingMs + 49L) / 50L);

        BukkitTask task = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            decayTasks.remove(entry.entityId());
            handleDecay(entry.entityId());
        }, delayTicks);

        decayTasks.put(entry.entityId(), task);
    }

    private void cancelDecayTask(UUID entityId) {
        BukkitTask existing = decayTasks.remove(entityId);
        if (existing != null) {
            existing.cancel();
        }
    }

    private void handleDecay(UUID entityId) {
        if (shuttingDown || !plugin.isEnabled()) {
            return;
        }

        PresentRegistry.PresentEntry entry = registry.removePresent(entityId);
        if (entry == null) {
            // Already claimed or cleared
            return;
        }

        removeEntityOrQueueAsync(entry.entityId(), entry.hologramId(), entry.worldName(),
                entry.getChunkX(), entry.getChunkZ(), true);

        Map<String, String> decayPlaceholders = new HashMap<>();
        decayPlaceholders.put("region", entry.region());
        Component decayMessage = plugin.getMessageManager().getMessage("decay-announcement", decayPlaceholders);

        for (Player player : Bukkit.getOnlinePlayers()) {
            player.sendMessage(decayMessage);
        }

        plugin.getLogger().info("[SpawnerManager] Present in region " + entry.region() + " has decayed due to inactivity.");
        spawnPresent();
    }

    public boolean isPendingRemoval(UUID entityId) {
        return registry.isPendingRemoval(entityId);
    }

    /**
     * Called when a player claims a present entity.
     */
    public void onPresentClaimed(UUID entityId, String fallbackHologramId) {
        cancelDecayTask(entityId);
        PresentRegistry.PresentEntry removed = registry.removePresent(entityId);
        registry.removePendingRemoval(entityId);

        String holoId = (removed != null && removed.hologramId() != null && !removed.hologramId().isEmpty())
                ? removed.hologramId()
                : fallbackHologramId;
        HologramHelper.removeHologram(holoId, plugin.getLogger());
        if (fallbackHologramId != null && !fallbackHologramId.equals(holoId)) {
            HologramHelper.removeHologram(fallbackHologramId, plugin.getLogger());
        }
    }

    /**
     * Counts all remaining active presents across both the persistent registry (loaded & unloaded)
     * and any loaded legacy present entities.
     */
    public int countRemainingPresents(UUID excludeId) {
        Set<UUID> remaining = new HashSet<>();
        for (PresentRegistry.PresentEntry entry : registry.getAllPresents()) {
            if (excludeId == null || !excludeId.equals(entry.entityId())) {
                remaining.add(entry.entityId());
            }
        }

        NamespacedKey key = plugin.getPresentKey();
        for (World world : Bukkit.getWorlds()) {
            for (Entity other : world.getEntities()) {
                if (!other.isValid() || other.isDead()) continue;
                UUID uid = other.getUniqueId();
                if (excludeId != null && excludeId.equals(uid)) continue;
                if (registry.isPendingRemoval(uid)) continue;
                if (other.getPersistentDataContainer().has(key, PersistentDataType.BYTE)) {
                    remaining.add(uid);
                }
            }
        }
        return remaining.size();
    }

    /**
     * Removes ALL tracked presents (both loaded and unloaded via async chunk load / load cleanup queue),
     * any loaded legacy present entities, and all associated/orphaned holograms.
     *
     * @return the number of presents cleared
     */
    public int clearAllPresents() {
        Set<UUID> clearedIds = new HashSet<>();

        for (BukkitTask task : decayTasks.values()) {
            task.cancel();
        }
        decayTasks.clear();

        List<PresentRegistry.PresentEntry> tracked = registry.drainAllPresents();
        for (PresentRegistry.PresentEntry entry : tracked) {
            clearedIds.add(entry.entityId());
            removeEntityOrQueueAsync(entry.entityId(), entry.hologramId(), entry.worldName(),
                    entry.getChunkX(), entry.getChunkZ(), false);
        }

        // Also clear any loaded untracked/legacy present entities
        for (World world : Bukkit.getWorlds()) {
            for (Entity entity : world.getEntities()) {
                PersistentDataContainer pdc = entity.getPersistentDataContainer();
                if (pdc.has(plugin.getPresentKey(), PersistentDataType.BYTE)) {
                    String holoId = pdc.get(hologramKey, PersistentDataType.STRING);
                    HologramHelper.removeHologram(holoId, plugin.getLogger());
                    entity.remove();
                    clearedIds.add(entity.getUniqueId());
                    registry.removePendingRemoval(entity.getUniqueId());
                }
            }
        }

        // Wipe any remaining orphaned evergreen_* holograms
        HologramHelper.removeAllPluginHolograms(plugin.getLogger());

        registry.save();

        plugin.getLogger().info("[SpawnerManager] Cleared " + clearedIds.size() + " present(s) (loaded and unloaded).");
        return clearedIds.size();
    }

    /**
     * Cleans up any entities belonging to pending unloaded-chunk removals when their chunk/entities load.
     */
    public void handleLoadedEntities(Collection<Entity> entities) {
        if (entities == null || entities.isEmpty()) {
            return;
        }
        for (Entity entity : entities) {
            UUID uid = entity.getUniqueId();
            if (!registry.isPendingRemoval(uid)) {
                continue;
            }
            PresentRegistry.PendingRemoval pending = registry.removePendingRemoval(uid);
            String pdcHolo = entity.getPersistentDataContainer().get(hologramKey, PersistentDataType.STRING);
            if (pdcHolo != null && !pdcHolo.isEmpty()) {
                HologramHelper.removeHologram(pdcHolo, plugin.getLogger());
            }
            if (pending != null && pending.hologramId() != null && !pending.hologramId().isEmpty()) {
                HologramHelper.removeHologram(pending.hologramId(), plugin.getLogger());
            }
            entity.remove();
        }
    }

    public void reconcileHologramsOnReload() {
        boolean enabled = plugin.getConfig().getBoolean("hologram.enabled", true);
        if (!enabled) {
            HologramHelper.removeAllPluginHolograms(plugin.getLogger());
            return;
        }

        HologramHelper.cleanupOrphanedHolograms(registry.getActiveHologramIds(), plugin.getLogger());
        for (PresentRegistry.PresentEntry entry : registry.getAllPresents()) {
            Location loc = entry.toSurfaceLocation();
            if (loc != null && entry.hologramId() != null && !entry.hologramId().isEmpty()) {
                createHologram(entry.hologramId(), loc);
            }
        }
    }

    private void removeEntityOrQueueAsync(
            UUID entityId,
            String hologramId,
            String worldName,
            int chunkX,
            int chunkZ,
            boolean saveRegistryImmediately
    ) {
        HologramHelper.removeHologram(hologramId, plugin.getLogger());

        Entity loaded = Bukkit.getEntity(entityId);
        if (loaded != null) {
            String pdcHolo = loaded.getPersistentDataContainer().get(hologramKey, PersistentDataType.STRING);
            if (pdcHolo != null && !pdcHolo.isEmpty() && !pdcHolo.equals(hologramId)) {
                HologramHelper.removeHologram(pdcHolo, plugin.getLogger());
            }
            loaded.remove();
            registry.removePendingRemoval(entityId);
            return;
        }

        PresentRegistry.PendingRemoval pending = new PresentRegistry.PendingRemoval(
                entityId, hologramId != null ? hologramId : "", worldName, chunkX, chunkZ
        );
        if (saveRegistryImmediately) {
            registry.addPendingRemoval(pending);
        } else {
            registry.addPendingRemovalWithoutSave(pending);
        }

        World world = Bukkit.getWorld(worldName);
        if (world == null || shuttingDown || !plugin.isEnabled()) {
            return;
        }

        if (world.isChunkLoaded(chunkX, chunkZ)) {
            Chunk chunk = world.getChunkAt(chunkX, chunkZ);
            if (chunk.isEntitiesLoaded()) {
                removeEntityFromChunk(chunk, pending);
                return;
            }
        }

        if (!world.isChunkGenerated(chunkX, chunkZ)) {
            registry.removePendingRemoval(entityId);
            return;
        }

        world.getChunkAtAsync(chunkX, chunkZ, false).whenComplete((chunk, throwable) -> {
            Runnable cleanupTask = () -> {
                if (shuttingDown || !plugin.isEnabled()) {
                    return;
                }
                if (throwable != null) {
                    plugin.getLogger().log(Level.WARNING, "[SpawnerManager] Async chunk load failed while removing present " + entityId, throwable);
                    return;
                }
                if (chunk == null) {
                    registry.removePendingRemoval(entityId);
                    return;
                }
                removeEntityFromChunk(chunk, pending);
            };

            if (Bukkit.isPrimaryThread()) {
                cleanupTask.run();
            } else {
                Bukkit.getScheduler().runTask(plugin, cleanupTask);
            }
        });
    }

    private void removeEntityFromChunk(Chunk chunk, PresentRegistry.PendingRemoval pending) {
        Entity found = Bukkit.getEntity(pending.entityId());
        if (found == null) {
            for (Entity entity : chunk.getEntities()) {
                if (pending.entityId().equals(entity.getUniqueId())) {
                    found = entity;
                    break;
                }
            }
        }

        if (found != null) {
            String pdcHolo = found.getPersistentDataContainer().get(hologramKey, PersistentDataType.STRING);
            if (pdcHolo != null && !pdcHolo.isEmpty()) {
                HologramHelper.removeHologram(pdcHolo, plugin.getLogger());
            }
            found.remove();
            registry.removePendingRemoval(pending.entityId());
        } else if (chunk.isEntitiesLoaded()) {
            // Chunk entities are loaded and target is already gone
            registry.removePendingRemoval(pending.entityId());
        }
    }

    private Set<Material> loadBlacklistedMaterials() {
        List<String> configured = plugin.getConfig().getStringList("restrictions.blacklisted-blocks");
        if (configured.isEmpty()) {
            return Collections.emptySet();
        }

        Set<Material> result = EnumSet.noneOf(Material.class);
        for (String entry : configured) {
            if (entry == null || entry.isBlank()) continue;
            Material mat = Material.matchMaterial(entry.trim());
            if (mat != null) {
                result.add(mat);
            } else {
                plugin.getLogger().warning("[SpawnerManager] Unknown material '" + entry + "' in restrictions.blacklisted-blocks; ignoring.");
            }
        }
        return result;
    }

    private boolean isBlacklisted(Block block, Set<Material> blacklistedMaterials) {
        if (blacklistedMaterials.isEmpty() || block == null) {
            return false;
        }

        if (block.isLiquid() && blacklistedMaterials.contains(block.getType())) {
            return true;
        }

        if (blacklistedMaterials.contains(block.getType())) {
            return true;
        }

        BlockData data = block.getBlockData();
        if (data instanceof Waterlogged waterlogged && waterlogged.isWaterlogged() && blacklistedMaterials.contains(Material.WATER)) {
            return true;
        }

        return false;
    }

    private boolean hasOpenSky(World world, int x, int startY, int z, Set<Material> blacklistedMaterials) {
        int maxY = world.getMaxHeight() - 1;
        for (int y = Math.max(world.getMinHeight(), startY); y <= maxY; y++) {
            Block above = world.getBlockAt(x, y, z);
            Material type = above.getType();
            if (!type.isAir() && (!above.isPassable() || above.isLiquid() || Tag.LEAVES.isTagged(type) || isBlacklisted(above, blacklistedMaterials))) {
                return false;
            }
        }
        return true;
    }

    private void createHologram(String id, Location baseLocation) {
        boolean enabled = plugin.getConfig().getBoolean("hologram.enabled", true);
        if (!enabled) return;

        double offset = plugin.getConfig().getDouble("hologram.height-offset", 1.15);
        Location holoLoc = baseLocation.clone().add(0, offset, 0);

        String holoText = plugin.getConfig().getString("hologram.text", "&e&l[?] Present");
        double scale = plugin.getConfig().getDouble("hologram.scale", 1.0);

        List<String> lines = new ArrayList<>();
        lines.add(holoText);

        HologramHelper.createOrReplaceHologram(id, holoLoc, lines, plugin.getLogger());
        if (scale != 1.0) {
            plugin.getLogger().fine("[SpawnerManager] Configured hologram scale " + scale + " for " + id);
        }
    }

    private ItemStack createPresentHead() {
        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta = (SkullMeta) head.getItemMeta();
        if (meta != null) {
            meta.displayName(Component.text("Holiday Present"));

            String base64Texture = plugin.getConfig().getString("present-head-texture", "");
            if (!base64Texture.isEmpty()) {
                try {
                    PlayerProfile profile = Bukkit.createProfile(UUID.randomUUID());
                    profile.setProperty(new ProfileProperty("textures", base64Texture));
                    meta.setPlayerProfile(profile);
                } catch (Exception e) {
                    plugin.getLogger().log(Level.WARNING, "[SpawnerManager] Failed to apply Base64 texture to present head.", e);
                }
            }

            head.setItemMeta(meta);
        }
        return head;
    }

    public void cancelTimer() {
        if (currentTask != null) {
            currentTask.cancel();
            currentTask = null;
        }
    }

    public void shutdown() {
        shuttingDown = true;
        cancelTimer();
        for (BukkitTask task : decayTasks.values()) {
            task.cancel();
        }
        decayTasks.clear();
        registry.save();
        // Remove all managed holograms on disable so no orphaned holograms remain;
        // holograms for active presents are restored from presents.yml on next enable.
        HologramHelper.removeAllPluginHolograms(plugin.getLogger());
    }
}
