package de.moritxius.limitedofflinemode;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Runs server work on the right thread for Paper/Spigot and for Folia.
 *
 * <p>Folia has no main thread: {@code BukkitScheduler} throws there, so server-wide work
 * goes to the global region and player work to the player's own region. The Folia
 * scheduler API is part of paper-api but missing on Spigot, so it is only called when
 * {@link #FOLIA} is true.</p>
 */
final class SchedulerCompat {

    /** Folia-only class. Checked once: a failed {@code Class.forName} throws on every call. */
    static final boolean FOLIA = classExists("io.papermc.paper.threadedregions.RegionizedServer");

    /** Folia's entity scheduler needs a delay of at least one tick. */
    private static final long NEXT_TICK = 1L;

    private SchedulerCompat() {}

    /** Runs {@code task} on the main thread (Paper/Spigot) or the global region thread (Folia). */
    static void runGlobal(Plugin plugin, Runnable task) {
        if (FOLIA) {
            Bukkit.getGlobalRegionScheduler().execute(plugin, task);
        } else {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    /**
     * Runs {@code task} on the thread that owns {@code player}: its region thread on Folia,
     * the main thread elsewhere. On Folia the task is dropped if the player has already left.
     */
    static void runForPlayer(Plugin plugin, Player player, Runnable task) {
        if (FOLIA) {
            player.getScheduler().execute(plugin, task, null, NEXT_TICK);
        } else if (Bukkit.isPrimaryThread()) {
            task.run();
        } else {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    private static boolean classExists(String className) {
        try {
            Class.forName(className);
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }
}
