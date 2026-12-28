package evergreen;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.logging.Level;

/**
 * Persistent registry of active presents and unloaded-chunk cleanup tasks,
 * stored in presents.yml inside the plugin's data folder.
 */
public class PresentRegistry {

    public record PresentEntry(
            UUID entityId,
            String hologramId,
            String region,
            String worldName,
            double x,
            double y,
            double z,
            long spawnedAtMs,
            long expiresAtMs
    ) {
        public int getChunkX() {
            return ((int) Math.floor(x)) >> 4;
        }

        public int getChunkZ() {
            return ((int) Math.floor(z)) >> 4;
        }

        public Location toSurfaceLocation() {
            World world = Bukkit.getWorld(worldName);
            return world != null ? new Location(world, x, y, z) : null;
        }
    }

    public record PendingRemoval(
            UUID entityId,
            String hologramId,
            String worldName,
            int chunkX,
            int chunkZ
    ) {
    }

    private final EvergreenPresentSpawner plugin;
    private final File registryFile;
    private final Map<UUID, PresentEntry> activePresents = new LinkedHashMap<>();
    private final Map<UUID, PendingRemoval> pendingRemovals = new LinkedHashMap<>();

    public PresentRegistry(EvergreenPresentSpawner plugin) {
        this.plugin = plugin;
        this.registryFile = new File(plugin.getDataFolder(), "presents.yml");
    }

    public synchronized void load() {
        activePresents.clear();
        pendingRemovals.clear();

        if (!registryFile.exists()) {
            return;
        }

        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(registryFile);

        ConfigurationSection presentsSec = yaml.getConfigurationSection("presents");
        if (presentsSec != null) {
            for (String key : presentsSec.getKeys(false)) {
                try {
                    UUID entityId = UUID.fromString(key);
                    ConfigurationSection sec = presentsSec.getConfigurationSection(key);
                    if (sec == null) continue;

                    String hologramId = sec.getString("hologram-id", "");
                    String region = sec.getString("region", "unknown");
                    String worldName = sec.getString("world", "");
                    if (worldName.isEmpty()) continue;

                    double x = sec.getDouble("x");
                    double y = sec.getDouble("y");
                    double z = sec.getDouble("z");
                    long spawnedAt = sec.getLong("spawned-at", 0L);
                    long expiresAt = sec.getLong("expires-at", 0L);

                    activePresents.put(entityId, new PresentEntry(
                            entityId, hologramId, region, worldName, x, y, z, spawnedAt, expiresAt
                    ));
                } catch (IllegalArgumentException e) {
                    plugin.getLogger().warning("[PresentRegistry] Invalid UUID key in presents.yml: " + key);
                }
            }
        }

        ConfigurationSection pendingSec = yaml.getConfigurationSection("pending-removals");
        if (pendingSec != null) {
            for (String key : pendingSec.getKeys(false)) {
                try {
                    UUID entityId = UUID.fromString(key);
                    ConfigurationSection sec = pendingSec.getConfigurationSection(key);
                    if (sec == null) continue;

                    String hologramId = sec.getString("hologram-id", "");
                    String worldName = sec.getString("world", "");
                    int chunkX = sec.getInt("chunk-x");
                    int chunkZ = sec.getInt("chunk-z");

                    pendingRemovals.put(entityId, new PendingRemoval(
                            entityId, hologramId, worldName, chunkX, chunkZ
                    ));
                } catch (IllegalArgumentException e) {
                    plugin.getLogger().warning("[PresentRegistry] Invalid pending-removal UUID in presents.yml: " + key);
                }
            }
        }

        plugin.getLogger().info("[PresentRegistry] Loaded " + activePresents.size()
                + " tracked present(s) and " + pendingRemovals.size() + " pending removal(s).");
    }

    public synchronized void save() {
        try {
            if (!plugin.getDataFolder().exists()) {
                plugin.getDataFolder().mkdirs();
            }

            YamlConfiguration yaml = new YamlConfiguration();

            for (PresentEntry entry : activePresents.values()) {
                String path = "presents." + entry.entityId();
                yaml.set(path + ".hologram-id", entry.hologramId());
                yaml.set(path + ".region", entry.region());
                yaml.set(path + ".world", entry.worldName());
                yaml.set(path + ".x", entry.x());
                yaml.set(path + ".y", entry.y());
                yaml.set(path + ".z", entry.z());
                yaml.set(path + ".spawned-at", entry.spawnedAtMs());
                yaml.set(path + ".expires-at", entry.expiresAtMs());
            }

            for (PendingRemoval removal : pendingRemovals.values()) {
                String path = "pending-removals." + removal.entityId();
                yaml.set(path + ".hologram-id", removal.hologramId());
                yaml.set(path + ".world", removal.worldName());
                yaml.set(path + ".chunk-x", removal.chunkX());
                yaml.set(path + ".chunk-z", removal.chunkZ());
            }

            yaml.save(registryFile);
        } catch (IOException e) {
            plugin.getLogger().log(Level.SEVERE, "[PresentRegistry] Failed to save presents.yml!", e);
        }
    }

    public synchronized void addPresent(PresentEntry entry) {
        activePresents.put(entry.entityId(), entry);
        save();
    }

    public synchronized PresentEntry removePresent(UUID entityId) {
        PresentEntry removed = activePresents.remove(entityId);
        if (removed != null) {
            save();
        }
        return removed;
    }

    public synchronized PresentEntry getPresent(UUID entityId) {
        return activePresents.get(entityId);
    }

    public synchronized List<PresentEntry> getAllPresents() {
        return new ArrayList<>(activePresents.values());
    }

    public synchronized int getActiveCount() {
        return activePresents.size();
    }

    public synchronized Set<String> getActiveHologramIds() {
        Set<String> ids = new HashSet<>();
        for (PresentEntry entry : activePresents.values()) {
            if (entry.hologramId() != null && !entry.hologramId().isEmpty()) {
                ids.add(entry.hologramId());
            }
        }
        return ids;
    }

    public synchronized List<PresentEntry> drainAllPresents() {
        List<PresentEntry> copy = new ArrayList<>(activePresents.values());
        activePresents.clear();
        return copy;
    }

    public synchronized void addPendingRemoval(PendingRemoval removal) {
        pendingRemovals.put(removal.entityId(), removal);
        save();
    }

    public synchronized void addPendingRemovalWithoutSave(PendingRemoval removal) {
        pendingRemovals.put(removal.entityId(), removal);
    }

    public synchronized PendingRemoval removePendingRemoval(UUID entityId) {
        PendingRemoval removed = pendingRemovals.remove(entityId);
        if (removed != null) {
            save();
        }
        return removed;
    }

    public synchronized boolean isPendingRemoval(UUID entityId) {
        return pendingRemovals.containsKey(entityId);
    }

    public synchronized List<PendingRemoval> getAllPendingRemovals() {
        return new ArrayList<>(pendingRemovals.values());
    }
}
