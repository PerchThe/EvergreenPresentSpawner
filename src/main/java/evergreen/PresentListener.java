package evergreen;

import eu.decentsoftware.holograms.api.DHAPI;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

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
        if (!entity.isValid()) {
            return;
        }

        PersistentDataContainer pdc = entity.getPersistentDataContainer();

        // Check if entity holds our custom tracking key
        if (pdc.has(plugin.getPresentKey(), PersistentDataType.BYTE)) {
            event.setCancelled(true);
            Player player = event.getPlayer();

            // 1. Remove the associated DecentHolograms hologram if present
            String hologramId = pdc.get(hologramKey, PersistentDataType.STRING);
            if (hologramId != null && !hologramId.isEmpty()) {
                DHAPI.removeHologram(hologramId);
            }

            // 2. Remove the present entity
            UUID removedId = entity.getUniqueId();
            entity.remove();

            // 3. Global found announcement
            Component announcement = Component.text(player.getName(), NamedTextColor.GOLD)
                    .append(Component.text(" has found the hidden present!", NamedTextColor.YELLOW));
            Bukkit.broadcast(announcement);

            // 4. Distribute rewards
            plugin.getLootManager().distributeLoot(player);

            // 5. Broadcast when all loaded presents have been found
            if (countRemainingPresents(removedId) == 0) {
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (countRemainingPresents(null) == 0) {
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

    private int countRemainingPresents(UUID excludeId) {
        int remaining = 0;
        NamespacedKey key = plugin.getPresentKey();
        for (World world : Bukkit.getWorlds()) {
            for (Entity other : world.getEntities()) {
                if (!other.isValid()) continue;
                if (excludeId != null && excludeId.equals(other.getUniqueId())) continue;
                if (other.getPersistentDataContainer().has(key, PersistentDataType.BYTE)) {
                    remaining++;
                }
            }
        }
        return remaining;
    }
}
