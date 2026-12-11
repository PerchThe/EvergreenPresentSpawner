package evergreen;

import eu.decentsoftware.holograms.api.DHAPI;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

public class PresentListener implements Listener {

    private final EvergreenPresentSpawner plugin;
    private final NamespacedKey hologramKey;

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
            entity.remove();

            // 3. Global found announcement
            Component announcement = Component.text(player.getName(), NamedTextColor.GOLD)
                    .append(Component.text(" has found the hidden present!", NamedTextColor.YELLOW));
            Bukkit.broadcast(announcement);

            // 4. Distribute rewards
            plugin.getLootManager().distributeLoot(player);
        }
    }
}