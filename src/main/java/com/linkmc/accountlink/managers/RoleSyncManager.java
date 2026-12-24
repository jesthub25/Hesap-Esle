package com.linkmc.accountlink.managers;

import com.linkmc.accountlink.AccountLinkPlugin;
import com.linkmc.accountlink.managers.DatabaseManager.ExpiredRole;
import com.linkmc.accountlink.managers.DatabaseManager.LinkedAccount;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.model.user.User;
import net.luckperms.api.model.user.UserManager;
import net.luckperms.api.query.QueryOptions;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

/** LuckPerms gruplarini Discord rollerine yansitir. Senkronizasyon tamamen async calisir. */
public class RoleSyncManager {

    private final AccountLinkPlugin plugin;
    /** Bukkit'in oyuncu listesi async okunamadigi icin ayri tutulur. */
    private final Set<UUID> online = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean cycleRunning = new AtomicBoolean();
    private BukkitTask syncTask;
    private BukkitTask expiryTask;
    private volatile long nextOfflineSync;

    public RoleSyncManager(AccountLinkPlugin plugin) {
        this.plugin = plugin;
    }

    /** Ana thread'de cagrilmalidir. */
    public void start() {
        for (Player player : Bukkit.getOnlinePlayers()) online.add(player.getUniqueId()); // /reload sonrasi
        ConfigManager config = plugin.getConfigManager();
        nextOfflineSync = 0L;
        syncTask = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::runCycle,
                100L, 20L * config.getSyncInterval());
        expiryTask = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::checkExpiredRoles,
                200L, 20L * config.getTempRoleCheckInterval());
    }

    public void stop() {
        if (syncTask != null) syncTask.cancel();
        if (expiryTask != null) expiryTask.cancel();
    }

    public void playerJoined(UUID uuid) { online.add(uuid); }
    public void playerLeft(UUID uuid)   { online.remove(uuid); }

    /** Cevrimici oyunculari her turda, cevrimdisi olanlari daha seyrek senkronize eder. */
    private void runCycle() {
        if (!plugin.getDiscordBotManager().isReady()) return;
        if (!cycleRunning.compareAndSet(false, true)) return; // onceki tur hala suruyor
        try {
            long now = System.nanoTime();
            boolean includeOffline = nextOfflineSync == 0L || now - nextOfflineSync >= 0;
            if (includeOffline) {
                nextOfflineSync = now + TimeUnit.SECONDS.toNanos(plugin.getConfigManager().getOfflineSyncInterval());
            }
            for (LinkedAccount account : plugin.getDatabaseManager().getAllAccounts()) {
                if (!plugin.isEnabled()) return;
                if (includeOffline || online.contains(account.uuid)) syncPlayer(account.uuid);
            }
            if (includeOffline) {
                for (UUID uuid : plugin.getDatabaseManager().getUnlinkedTimerOwners()) {
                    if (!plugin.isEnabled()) return;
                    pruneTimers(uuid);
                }
            }
        } catch (RuntimeException e) {
            logFailure("Senkronizasyon turu", e);
        } finally {
            cycleRunning.set(false);
        }
    }

    /** Tek oyuncuyu senkronize eder. Ana thread disinda cagrilmalidir. */
    public void syncPlayer(UUID uuid) {
        try {
            DiscordBotManager bot = plugin.getDiscordBotManager();
            DatabaseManager db = plugin.getDatabaseManager();
            if (!bot.isReady()) return;
            LinkedAccount account = db.getAccount(uuid);
            if (account == null) return;

            ConfigManager config = plugin.getConfigManager();
            Map<String, ConfigManager.RoleInfo> mapping = config.getRoleMapping();
            Map<String, Long> desired = desiredRoles(loadGroups(uuid), mapping);
            Map<String, Boolean> timers = clearStaleTimers(uuid, desired, mapping);

            // Uye sunucuda degilse sayaci bosuna baslatma; katilinca tekrar senkronize edilir
            if (!bot.isGuildMember(account.discordId)) return;

            Set<String> add = new HashSet<>();
            Set<String> remove = new HashSet<>();
            for (ConfigManager.RoleInfo info : mapping.values()) {
                if (!desired.containsKey(info.getRoleId())) remove.add(info.getRoleId());
            }
            for (Map.Entry<String, Long> entry : desired.entrySet()) {
                String roleId = entry.getKey();
                if (Boolean.TRUE.equals(timers.get(roleId))) {
                    remove.add(roleId);
                    continue;
                }
                if (entry.getValue() > 0 && !timers.containsKey(roleId)) {
                    db.startRoleTimer(uuid, account.discordId, roleId, entry.getValue());
                }
                add.add(roleId);
            }
            String verificationRole = config.getVerificationRoleId();
            if (!verificationRole.isEmpty()) {
                add.add(verificationRole);
                remove.remove(verificationRole);
            }

            // LuckPerms yuklenirken esleme kaldirilmis olabilir; rolleri geri verme
            LinkedAccount current = db.getAccount(uuid);
            if (current != null && current.discordId.equals(account.discordId)) {
                bot.updateRoles(account.discordId, add, remove);
            }
        } catch (Exception e) {
            logFailure("Senkronizasyon (" + uuid + ")", e);
        }
    }

    /** Rol ID -> sure (saniye, 0 = sonsuz). Ayni role birden cok grup denk gelirse en uzun sure gecerlidir. */
    static Map<String, Long> desiredRoles(Set<String> groups, Map<String, ConfigManager.RoleInfo> mapping) {
        Map<String, Long> desired = new HashMap<>();
        for (String group : groups) {
            ConfigManager.RoleInfo info = mapping.get(group);
            if (info == null) continue;
            desired.merge(info.getRoleId(), info.getDurationSeconds(),
                    (a, b) -> a == 0L || b == 0L ? 0L : Math.max(a, b));
        }
        return desired;
    }

    /** Grubu biten veya artik sonsuz olan rollerin sayaclarini siler; kalanlari doner. */
    private Map<String, Boolean> clearStaleTimers(UUID uuid, Map<String, Long> desired,
                                                  Map<String, ConfigManager.RoleInfo> mapping) {
        DatabaseManager db = plugin.getDatabaseManager();
        Map<String, Boolean> timers = db.getRoleTimers(uuid);
        if (timers.isEmpty()) return timers;

        Set<String> mapped = new HashSet<>();
        for (ConfigManager.RoleInfo info : mapping.values()) mapped.add(info.getRoleId());
        timers.keySet().removeIf(roleId -> {
            // Config'ten gecici olarak cikarilan rolun sayaci korunur
            if (!mapped.contains(roleId)) return false;
            Long duration = desired.get(roleId);
            if (duration != null && duration > 0) return false;
            db.deleteRoleTimer(uuid, roleId);
            return true;
        });
        return timers;
    }

    private void pruneTimers(UUID uuid) {
        try {
            Map<String, ConfigManager.RoleInfo> mapping = plugin.getConfigManager().getRoleMapping();
            clearStaleTimers(uuid, desiredRoles(loadGroups(uuid), mapping), mapping);
        } catch (Exception e) {
            logFailure("Sure temizligi (" + uuid + ")", e);
        }
    }

    private Set<String> loadGroups(UUID uuid) throws Exception {
        UserManager users = plugin.getLuckPerms().getUserManager();
        User user = users.getUser(uuid);
        if (user == null) user = users.loadUser(uuid).get(15, TimeUnit.SECONDS);

        QueryOptions options = plugin.getLuckPerms().getContextManager().getStaticQueryOptions();
        Set<String> groups = new HashSet<>();
        for (Group group : user.getInheritedGroups(options)) {
            groups.add(group.getName().toLowerCase(Locale.ROOT));
        }
        groups.add(user.getPrimaryGroup().toLowerCase(Locale.ROOT));
        return groups;
    }

    private void checkExpiredRoles() {
        // Bot cevrimdisiyken isaretleme; rol alinamadan sure "islenmis" sayilmasin
        if (!plugin.getDiscordBotManager().isReady()) return;
        try {
            for (ExpiredRole role : plugin.getDatabaseManager().markExpiredRoles()) {
                if (plugin.getDatabaseManager().getAccount(role.uuid) == null) continue;
                syncPlayer(role.uuid);
                plugin.runSync(() -> {
                    Player player = Bukkit.getPlayer(role.uuid);
                    if (player != null) plugin.getConfigManager().send(player, "role-expired");
                });
            }
        } catch (RuntimeException e) {
            logFailure("Rol suresi kontrolu", e);
        }
    }

    private void logFailure(String what, Exception e) {
        if (!plugin.isEnabled()) return; // kapanis sirasinda yarida kalan gorev
        plugin.getLogger().log(Level.WARNING, what + " basarisiz", e);
    }
}
