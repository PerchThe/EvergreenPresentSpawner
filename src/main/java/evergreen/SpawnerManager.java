package evergreen;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import eu.decentsoftware.holograms.api.DHAPI;
import eu.decentsoftware.holograms.api.holograms.Hologram;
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
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;

public class SpawnerManager {

    private final EvergreenPresentSpawner plugin;
    private final NamespacedKey hologramKey;
    private BukkitTask currentTask;
    private final Random random = new Random();

    public SpawnerManager(EvergreenPresentSpawner plugin) {
        this.plugin = plugin;
        this.hologramKey = new NamespacedKey(plugin, "hologram_id");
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
            spawnPresent();
            scheduleNextSpawn();
        }, delayTicks);
    }

    public void spawnPresent() {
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
            boolean requireOpenSky = plugin.getConfig().getBoolean("restrictions.require-open-sky", true);
            int maxAttempts = Math.max(1, plugin.getConfig().getInt("restrictions.max-spawn-attempts", 25));
            double presentYOffset = plugin.getConfig().getDouble("present.y-offset", -0.65);
            Set<Material> blacklistedMaterials = loadBlacklistedMaterials();

            Location surfaceLocation = null;
            Location entitySpawnLocation = null;

            for (int attempt = 0; attempt < maxAttempts; attempt++) {
                int candidateX = ThreadLocalRandom.current().nextInt(minX, maxX + 1);
                int candidateZ = ThreadLocalRandom.current().nextInt(minZ, maxZ + 1);

                int rawY = world.getHighestBlockYAt(candidateX, candidateZ);
                Block topBlock = world.getBlockAt(candidateX, rawY, candidateZ);

                while (rawY > world.getMinHeight() && (!topBlock.getType().isSolid() || topBlock.isPassable())) {
                    rawY--;
                    topBlock = world.getBlockAt(candidateX, rawY, candidateZ);
                }

                int targetY = rawY + 1;
                if (aboveSeaLevelOnly && targetY < minYLevel) {
                    targetY = minYLevel;
                }

                Block surfaceBlock = world.getBlockAt(candidateX, targetY - 1, candidateZ);
                Block spawnBlock = world.getBlockAt(candidateX, targetY, candidateZ);

                if (isBlacklisted(surfaceBlock, blacklistedMaterials) || isBlacklisted(spawnBlock, blacklistedMaterials)) {
                    continue;
                }

                if (requireOpenSky && !hasOpenSky(world, candidateX, targetY + 1, candidateZ, blacklistedMaterials)) {
                    continue;
                }

                surfaceLocation = new Location(world, candidateX + 0.5, targetY, candidateZ + 0.5);
                entitySpawnLocation = new Location(world, candidateX + 0.5, targetY + presentYOffset, candidateZ + 0.5);
                break;
            }

            if (entitySpawnLocation == null || surfaceLocation == null) {
                plugin.getLogger().warning("[SpawnerManager] Could not find a valid spawn location in region '" + selectedKey + "' after " + maxAttempts + " attempts.");
                return;
            }

            final Location finalEntityLocation = entitySpawnLocation;
            final Location finalSurfaceLocation = surfaceLocation;
            String hologramId = "evergreen_" + UUID.randomUUID().toString().substring(0, 8);
            createHologram(hologramId, finalSurfaceLocation);

            world.spawn(finalEntityLocation, ArmorStand.class, armorStand -> {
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

                boolean decayEnabled = plugin.getConfig().getBoolean("decay-timer.enabled", true);
                long decaySeconds = plugin.getConfig().getLong("decay-timer.seconds", 1800);

                if (decayEnabled && decaySeconds > 0) {
                    Bukkit.getScheduler().runTaskLater(plugin, () -> {
                        if (armorStand.isValid() && !armorStand.isDead()) {
                            DHAPI.removeHologram(hologramId);
                            armorStand.remove();

                            Map<String, String> decayPlaceholders = new HashMap<>();
                            decayPlaceholders.put("region", selectedKey);
                            Component decayMessage = plugin.getMessageManager().getMessage("decay-announcement", decayPlaceholders);

                            for (Player player : Bukkit.getOnlinePlayers()) {
                                player.sendMessage(decayMessage);
                            }

                            plugin.getLogger().info("[SpawnerManager] Present in region " + selectedKey + " has decayed due to inactivity.");
                            spawnPresent();
                        }
                    }, decaySeconds * 20L);
                }
            });

            plugin.getLogger().info("[SpawnerManager] Present successfully spawned! Region: " + selectedKey +
                    " | World: " + world.getName() +
                    " | X: " + finalSurfaceLocation.getBlockX() +
                    " | Y: " + finalSurfaceLocation.getBlockY() +
                    " | Z: " + finalSurfaceLocation.getBlockZ());

            Map<String, String> placeholders = new HashMap<>();
            placeholders.put("region", selectedKey);
            Component announcement = plugin.getMessageManager().getMessage("spawn-announcement", placeholders);

            for (Player player : Bukkit.getOnlinePlayers()) {
                player.sendMessage(announcement);
            }

        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "[SpawnerManager] An unexpected error occurred while spawning a present!", e);
        }
    }

    /**
     * Removes all currently loaded present entities and their associated holograms across all worlds.
     *
     * @return the number of presents cleared
     */
    public int clearAllPresents() {
        int clearedCount = 0;

        for (World world : Bukkit.getWorlds()) {
            for (Entity entity : world.getEntities()) {
                PersistentDataContainer pdc = entity.getPersistentDataContainer();
                if (pdc.has(plugin.getPresentKey(), PersistentDataType.BYTE)) {
                    String holoId = pdc.get(hologramKey, PersistentDataType.STRING);
                    if (holoId != null && !holoId.isEmpty()) {
                        DHAPI.removeHologram(holoId);
                    }
                    entity.remove();
                    clearedCount++;
                }
            }
        }

        plugin.getLogger().info("[SpawnerManager] Cleared " + clearedCount + " loaded present(s).");
        return clearedCount;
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
            if (!above.isEmpty() && (!above.isPassable() || isBlacklisted(above, blacklistedMaterials))) {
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

        Hologram hologram = DHAPI.createHologram(id, holoLoc, lines);
        if (hologram != null && scale != 1.0) {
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
}