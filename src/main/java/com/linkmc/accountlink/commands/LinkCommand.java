package com.linkmc.accountlink.commands;

import com.linkmc.accountlink.AccountLinkPlugin;
import com.linkmc.accountlink.managers.ConfigManager;
import com.linkmc.accountlink.managers.DatabaseManager.LinkedAccount;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.logging.Level;

public class LinkCommand implements CommandExecutor, TabCompleter {

    private static final String USE_PERMISSION = "accountlink.use";
    private static final String ADMIN_PERMISSION = "accountlink.admin";
    private static final int MAX_SUGGESTIONS = 50;

    private final AccountLinkPlugin plugin;

    public LinkCommand(AccountLinkPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        ConfigManager config = plugin.getConfigManager();

        if (args.length == 0) {
            createCode(sender);
            return true;
        }
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            config.send(sender, "no-permission");
            return true;
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "kontrol":
                if (args.length < 2) config.send(sender, "usage-check", "%label%", label);
                else withTarget(sender, args[1], (uuid, name) -> check(sender, uuid, name));
                break;
            case "kaldir":
            case "sil":
                if (args.length < 2) config.send(sender, "usage-remove", "%label%", label);
                else withTarget(sender, args[1], (uuid, name) -> remove(sender, uuid, name));
                break;
            case "reload":
                config.send(sender, plugin.reloadPlugin() ? "reload-success" : "reload-failed");
                break;
            default:
                config.send(sender, "usage", "%label%", label);
                break;
        }
        return true;
    }

    // ---------------------------------------------------------------
    //  /hesapesle
    // ---------------------------------------------------------------

    private void createCode(CommandSender sender) {
        ConfigManager config = plugin.getConfigManager();
        if (!(sender instanceof Player)) {
            config.send(sender, "players-only");
            return;
        }
        if (!sender.hasPermission(USE_PERMISSION)) {
            config.send(sender, "no-permission");
            return;
        }
        UUID uuid = ((Player) sender).getUniqueId();
        runAsync(sender, () -> {
            LinkedAccount account = plugin.getDatabaseManager().getAccount(uuid);
            if (account != null) {
                reply(sender, "already-linked", "%info%", account.getDiscordInfo());
                return;
            }
            if (!plugin.getDiscordBotManager().isReady()) {
                reply(sender, "bot-offline"); // kod girilecek yer yokken kod verme
                return;
            }
            reply(sender, "code-generated",
                    "%code%", plugin.getLinkManager().generateCode(uuid),
                    "%minutes%", String.valueOf(config.getCodeExpireMinutes()));
        });
    }

    // ---------------------------------------------------------------
    //  /hesapesle kontrol | kaldir <oyuncu>
    // ---------------------------------------------------------------

    private void check(CommandSender sender, UUID uuid, String name) {
        LinkedAccount account = plugin.getDatabaseManager().getAccount(uuid);
        if (account == null) reply(sender, "player-not-linked", "%player%", name);
        else reply(sender, "link-info", "%player%", name, "%discord%", account.getDiscordInfo());
    }

    private void remove(CommandSender sender, UUID uuid, String name) {
        boolean botReady = plugin.getDiscordBotManager().isReady();
        if (plugin.getLinkManager().unlink(uuid) == null) {
            reply(sender, "player-not-linked", "%player%", name);
            return;
        }
        reply(sender, "link-removed", "%player%", name);
        if (!botReady) reply(sender, "roles-not-removed");
    }

    private interface TargetAction {
        void run(UUID uuid, String name);
    }

    /** Hedefi bulup islemi async calistirir: once cevrimici, sonra esli kayit, en son sunucu gecmisi. */
    private void withTarget(CommandSender sender, String input, TargetAction action) {
        Player onlinePlayer = Bukkit.getPlayerExact(input);
        if (onlinePlayer != null) {
            UUID uuid = onlinePlayer.getUniqueId();
            String name = onlinePlayer.getName();
            runAsync(sender, () -> action.run(uuid, name));
            return;
        }
        runAsync(sender, () -> {
            LinkedAccount account = plugin.getDatabaseManager().getAccountByName(input);
            if (account != null) {
                action.run(account.uuid, account.mcName);
                return;
            }
            // Mojang'a istek atabilir; bu yuzden ana thread'de cagrilmaz
            @SuppressWarnings("deprecation")
            OfflinePlayer offline = Bukkit.getOfflinePlayer(input);
            if (!offline.hasPlayedBefore()) {
                reply(sender, "player-not-found");
                return;
            }
            action.run(offline.getUniqueId(), offline.getName() != null ? offline.getName() : input);
        });
    }

    private void runAsync(CommandSender sender, Runnable task) {
        plugin.runAsync(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.SEVERE, "Komut calistirilamadi", e);
                reply(sender, "error");
            }
        });
    }

    private void reply(CommandSender sender, String key, String... placeholders) {
        plugin.runSync(() -> plugin.getConfigManager().send(sender, key, placeholders));
    }

    // ---------------------------------------------------------------
    //  Tab tamamlama
    // ---------------------------------------------------------------

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 0 || args.length > 2 || !sender.hasPermission(ADMIN_PERMISSION)) {
            return Collections.emptyList();
        }
        Collection<String> options;
        if (args.length == 1) {
            options = Arrays.asList("kontrol", "kaldir", "reload");
        } else {
            String sub = args[0].toLowerCase(Locale.ROOT);
            if (!sub.equals("kontrol") && !sub.equals("kaldir") && !sub.equals("sil")) return Collections.emptyList();
            options = plugin.getDatabaseManager().getLinkedNames();
        }

        String typed = args[args.length - 1].toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        for (String option : options) {
            if (option.toLowerCase(Locale.ROOT).startsWith(typed)) matches.add(option);
        }
        Collections.sort(matches, String.CASE_INSENSITIVE_ORDER);
        return matches.size() > MAX_SUGGESTIONS ? new ArrayList<>(matches.subList(0, MAX_SUGGESTIONS)) : matches;
    }
}
