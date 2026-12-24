package com.linkmc.accountlink.listeners;

import com.linkmc.accountlink.AccountLinkPlugin;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.UUID;

public class PlayerListener implements Listener {

    private static final long JOIN_DELAY_TICKS = 60L;

    private final AccountLinkPlugin plugin;

    public PlayerListener(AccountLinkPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        String name = event.getPlayer().getName();
        plugin.getRoleSyncManager().playerJoined(uuid);

        plugin.runAsyncLater(() -> {
            plugin.getLinkManager().handleJoin(uuid, name);
            if (plugin.getConfigManager().syncOnJoin()) plugin.getRoleSyncManager().syncPlayer(uuid);
        }, JOIN_DELAY_TICKS);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        plugin.getRoleSyncManager().playerLeft(event.getPlayer().getUniqueId());
    }
}
