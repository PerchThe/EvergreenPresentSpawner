package evergreen;

import eu.decentsoftware.holograms.api.DHAPI;
import eu.decentsoftware.holograms.api.DecentHolograms;
import eu.decentsoftware.holograms.api.DecentHologramsAPI;
import eu.decentsoftware.holograms.api.holograms.Hologram;
import eu.decentsoftware.holograms.api.holograms.HologramManager;
import org.bukkit.Bukkit;
import org.bukkit.Location;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Safe bridge for optional DecentHolograms integration.
 * Avoids loading DecentHolograms classes when the softdepend plugin is absent.
 */
public final class HologramHelper {

    public static final String HOLOGRAM_PREFIX = "evergreen_";

    private HologramHelper() {
    }

    public static boolean isAvailable() {
        if (!Bukkit.getPluginManager().isPluginEnabled("DecentHolograms")) {
            return false;
        }
        try {
            return Impl.isRunning();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void createOrReplaceHologram(String id, Location location, List<String> lines, Logger logger) {
        if (id == null || id.isEmpty() || location == null || location.getWorld() == null || !isAvailable()) {
            return;
        }
        try {
            Impl.createOrReplace(id, location, lines);
        } catch (Throwable t) {
            if (logger != null) {
                logger.log(Level.WARNING, "[HologramHelper] Failed to create hologram '" + id + "'.", t);
            }
        }
    }

    public static void removeHologram(String id, Logger logger) {
        if (id == null || id.isEmpty() || !isAvailable()) {
            return;
        }
        try {
            Impl.remove(id);
        } catch (Throwable t) {
            if (logger != null) {
                logger.log(Level.WARNING, "[HologramHelper] Failed to remove hologram '" + id + "'.", t);
            }
        }
    }

    public static int cleanupOrphanedHolograms(Set<String> activeHologramIds, Logger logger) {
        if (!isAvailable()) {
            return 0;
        }
        try {
            return Impl.cleanupOrphaned(activeHologramIds != null ? activeHologramIds : Collections.emptySet());
        } catch (Throwable t) {
            if (logger != null) {
                logger.log(Level.WARNING, "[HologramHelper] Failed to clean up orphaned holograms.", t);
            }
            return 0;
        }
    }

    public static int removeAllPluginHolograms(Logger logger) {
        return cleanupOrphanedHolograms(Collections.emptySet(), logger);
    }

    /**
     * Isolated holder class so DecentHolograms types are only resolved when the plugin is enabled.
     */
    private static final class Impl {

        static boolean isRunning() {
            return DecentHologramsAPI.isRunning();
        }

        static void createOrReplace(String id, Location location, List<String> lines) {
            if (DHAPI.getHologram(id) != null) {
                DHAPI.removeHologram(id);
            }
            Hologram holo = DHAPI.createHologram(id, location, false, lines);
            if (holo != null) {
                holo.setSaveToFile(false);
            }
        }

        static void remove(String id) {
            if (DHAPI.getHologram(id) != null) {
                DHAPI.removeHologram(id);
            }
        }

        static int cleanupOrphaned(Set<String> activeIds) {
            DecentHolograms api = DecentHologramsAPI.get();
            if (api == null) return 0;
            HologramManager manager = api.getHologramManager();
            if (manager == null) return 0;

            int removed = 0;
            List<String> names = new ArrayList<>(manager.getHologramNames());
            for (String name : names) {
                if (name != null && name.startsWith(HOLOGRAM_PREFIX) && !activeIds.contains(name)) {
                    DHAPI.removeHologram(name);
                    removed++;
                }
            }
            return removed;
        }
    }
}
