package evergreen;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.util.Arrays;
import java.util.UUID;

public class PresentListener implements Listener {

    private final EvergreenPresentSpawner plugin;
    private final NamespacedKey hologramKey;
    private long lastAllFoundBroadcastMs = 0L;

    public PresentListener(EvergreenPresentSpawner plugin) {
        this.plugin = plugin;
        this.hologramKey = new NamespacedKey(plugin, "hologram_id");
    }

    @EventHandler
    public void onInteractEntity(PlayerInteractAtEntityEvent event) {
        Entity entity = event.getRightClicked();
        if (!entity.isValid() || entity.isDead()) {
            return;
        }

        PersistentDataContainer pdc = entity.getPersistentDataContainer();

        // Check if entity holds our custom tracking key
        if (pdc.has(plugin.getPresentKey(), PersistentDataType.BYTE)) {
            event.setCancelled(true);
            Player player = event.getPlayer();

            String hologramId = pdc.get(hologramKey, PersistentDataType.STRING);
            UUID removedId = entity.getUniqueId();

            // If this present was already decayed/cleared while unloaded, remove silently without rewarding
            if (plugin.getSpawnerManager().isPendingRemoval(removedId)) {
                entity.remove();
                plugin.getSpawnerManager().onPresentClaimed(removedId, hologramId);
                return;
            }

            // 1. Remove the present entity first so duplicate hand events cannot double-claim
            entity.remove();

            // 2. Unregister from persistent registry, cancel decay task, and remove hologram
            plugin.getSpawnerManager().onPresentClaimed(removedId, hologramId);

            // 3. Global found announcement
            Component announcement = Component.text(player.getName(), NamedTextColor.GOLD)
                    .append(Component.text(" has found the hidden present!", NamedTextColor.YELLOW));
            Bukkit.broadcast(announcement);

            // 4. Distribute rewards
            plugin.getLootManager().distributeLoot(player);

            // 5. Broadcast ONLY when ALL tracked presents (loaded AND unloaded) have been found
            if (plugin.getSpawnerManager().countRemainingPresents(removedId) == 0) {
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (plugin.getSpawnerManager().countRemainingPresents(null) == 0) {
                        long now = System.currentTimeMillis();
                        if (now - lastAllFoundBroadcastMs >= 1000L) {
                            lastAllFoundBroadcastMs = now;
                            Bukkit.broadcast(plugin.getMessageManager().getMessage("all-presents-found"));
                        }
                    }
                }, 1L);
            }
        }
    }

    @EventHandler
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        plugin.getSpawnerManager().handleLoadedEntities(event.getEntities());
    }

    @EventHandler
    public void onChunkLoad(ChunkLoadEvent event) {
        if (event.getChunk().isEntitiesLoaded()) {
            plugin.getSpawnerManager().handleLoadedEntities(Arrays.asList(event.getChunk().getEntities()));
        }
    }
}
