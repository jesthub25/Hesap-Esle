package com.linkmc.accountlink;

import com.linkmc.accountlink.commands.LinkCommand;
import com.linkmc.accountlink.listeners.PlayerListener;
import com.linkmc.accountlink.managers.ConfigManager;
import com.linkmc.accountlink.managers.DatabaseManager;
import com.linkmc.accountlink.managers.DiscordBotManager;
import com.linkmc.accountlink.managers.LinkManager;
import com.linkmc.accountlink.managers.RoleSyncManager;
import net.luckperms.api.LuckPerms;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.logging.Level;

public final class AccountLinkPlugin extends JavaPlugin {

    private ConfigManager configManager;
    private DatabaseManager databaseManager;
    private LinkManager linkManager;
    private DiscordBotManager discordBotManager;
    private RoleSyncManager roleSyncManager;
    private LuckPerms luckPerms;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.configManager = new ConfigManager(this);

        if (!setupLuckPerms()) {
            getLogger().severe("LuckPerms bulunamadi! Plugin kapatiliyor.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        try {
            this.databaseManager = new DatabaseManager(getDataFolder(), getLogger());
            this.databaseManager.init();
        } catch (Exception | LinkageError e) {
            // LinkageError: surucu/native kutuphane sorunlari Exception degildir
            getLogger().log(Level.SEVERE, "Database acilamadi! Plugin kapatiliyor.", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.linkManager = new LinkManager(this);
        this.discordBotManager = new DiscordBotManager(this);
        this.roleSyncManager = new RoleSyncManager(this);

        getServer().getPluginManager().registerEvents(new PlayerListener(this), this);

        PluginCommand cmd = getCommand("hesapesle");
        if (cmd != null) {
            LinkCommand linkCommand = new LinkCommand(this);
            cmd.setExecutor(linkCommand);
            cmd.setTabCompleter(linkCommand);
        }

        runAsync(() -> linkManager.fillMissingNames());
        roleSyncManager.start();
        // Discord girisi saniyeler surebilir; sunucuyu bekletmemek icin arka planda
        discordBotManager.connectAsync();

        getLogger().info("AccountLink aktif! v" + getDescription().getVersion());
    }

    @Override
    public void onDisable() {
        if (roleSyncManager != null) roleSyncManager.stop();
        if (discordBotManager != null) discordBotManager.shutdown();
        if (databaseManager != null) databaseManager.close();
        getLogger().info("AccountLink devre disi!");
    }

    /**
     * config.yml'yi yeniden okur, zamanlayicilari yeniden kurar ve gerekirse botu tekrar baglar.
     *
     * @return config.yml bozuksa false (eski ayarlar kullanilmaya devam eder)
     */
    public boolean reloadPlugin() {
        if (!configManager.reload()) return false;
        roleSyncManager.stop();
        roleSyncManager.start();
        discordBotManager.reconnectIfNeeded();
        return true;
    }

    private boolean setupLuckPerms() {
        RegisteredServiceProvider<LuckPerms> provider =
                Bukkit.getServicesManager().getRegistration(LuckPerms.class);
        if (provider == null) return false;
        luckPerms = provider.getProvider();
        return true;
    }

    /** Ana thread'de calistirir. Plugin kapaniyorsa sessizce atlar. */
    public void runSync(Runnable task) {
        if (!isEnabled()) return;
        try {
            Bukkit.getScheduler().runTask(this, task);
        } catch (IllegalPluginAccessException ignored) {
            // isEnabled() kontrolu ile kayit arasinda plugin kapandi
        }
    }

    /** Ana thread disinda calistirir. Plugin kapaniyorsa sessizce atlar. */
    public void runAsync(Runnable task) {
        runAsyncLater(task, 0L);
    }

    public void runAsyncLater(Runnable task, long delayTicks) {
        if (!isEnabled()) return;
        try {
            Bukkit.getScheduler().runTaskLaterAsynchronously(this, task, delayTicks);
        } catch (IllegalPluginAccessException ignored) {
            // isEnabled() kontrolu ile kayit arasinda plugin kapandi
        }
    }

    public ConfigManager getConfigManager()         { return configManager; }
    public DatabaseManager getDatabaseManager()     { return databaseManager; }
    public LinkManager getLinkManager()             { return linkManager; }
    public DiscordBotManager getDiscordBotManager() { return discordBotManager; }
    public RoleSyncManager getRoleSyncManager()     { return roleSyncManager; }
    public LuckPerms getLuckPerms()                 { return luckPerms; }
}
