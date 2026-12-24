package com.linkmc.accountlink.managers;

import com.linkmc.accountlink.AccountLinkPlugin;
import com.linkmc.accountlink.managers.DatabaseManager.LinkResult;
import com.linkmc.accountlink.managers.DatabaseManager.LinkedAccount;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Esleme akisi. DB'ye dokunan metotlar ana thread disinda cagrilmalidir. */
public class LinkManager {

    private static final int MAX_CODE_ATTEMPTS = 50;

    private final AccountLinkPlugin plugin;
    private final SecureRandom random = new SecureRandom();

    public LinkManager(AccountLinkPlugin plugin) {
        this.plugin = plugin;
    }

    /** Oyuncuya kod uretir; gecerli kodu varsa onu doner. */
    public String generateCode(UUID uuid) {
        DatabaseManager db = plugin.getDatabaseManager();
        ConfigManager config = plugin.getConfigManager();

        String existing = db.getCode(uuid);
        // Uzunluk ayari degistiyse eski kod Discord tarafinda artik taninmaz
        if (existing != null && existing.length() == config.getCodeLength()) return existing;

        String chars = config.getCodeCharacters();
        int length = config.getCodeLength();
        for (int attempt = 0; attempt < MAX_CODE_ATTEMPTS; attempt++) {
            StringBuilder sb = new StringBuilder(length);
            for (int i = 0; i < length; i++) {
                sb.append(chars.charAt(random.nextInt(chars.length())));
            }
            String code = sb.toString();
            if (db.saveCode(uuid, code, config.getCodeExpireMinutes())) return code;
        }
        throw new IllegalStateException("Bos kod bulunamadi, code.length degerini artirin");
    }

    /** Discord'da yazilan kodu dogrular ve basariliysa eslemeyi tamamlar. */
    public LinkResult link(String code, String discordId, String discordName) {
        DatabaseManager db = plugin.getDatabaseManager();
        LinkResult result = db.linkWithCode(code, discordId, discordName);
        if (result.status != LinkResult.Status.SUCCESS) return result;

        UUID uuid = result.uuid;
        db.updateName(uuid, Bukkit.getOfflinePlayer(uuid).getName());

        boolean rewardEnabled = !plugin.getConfigManager().getRewardCommand().isEmpty();
        boolean alreadyRewarded = rewardEnabled && db.hasReceivedReward(discordId, uuid);
        if (rewardEnabled && !alreadyRewarded) db.addPendingReward(uuid, discordId);

        plugin.runSync(() -> {
            Player player = Bukkit.getPlayer(uuid);
            if (player == null) return; // odul bekliyorsa sonraki giriste verilir
            ConfigManager config = plugin.getConfigManager();
            config.send(player, "link-success", "%discord%", discordName, "%id%", discordId);
            if (alreadyRewarded) config.send(player, "reward-already-received");
            else if (rewardEnabled) deliverPendingReward(player);
        });
        return result;
    }

    /**
     * Eslemeyi siler, Discord rollerini alir ve oyuncuya haber verir.
     *
     * @return silinen esleme, zaten yoksa null
     */
    public LinkedAccount unlink(UUID uuid) {
        LinkedAccount removed = plugin.getDatabaseManager().unlink(uuid);
        if (removed == null) return null;

        ConfigManager config = plugin.getConfigManager();
        Set<String> roles = new HashSet<>();
        roles.add(config.getVerificationRoleId()); // eslemesi olmayan "dogrulanmis" kalamaz
        if (config.removeRolesWhenUnlinked()) {
            for (ConfigManager.RoleInfo info : config.getRoleMapping().values()) roles.add(info.getRoleId());
        }
        plugin.getDiscordBotManager().updateRoles(removed.discordId, Collections.emptySet(), roles);
        // Yeni eslenip hemen kaldirildiysa yoldaki rol istekleri henuz onbellekte gorunmez
        plugin.runAsyncLater(() -> {
            if (plugin.getDatabaseManager().getAccountByDiscord(removed.discordId) == null) {
                plugin.getDiscordBotManager().updateRoles(removed.discordId, Collections.emptySet(), roles);
            }
        }, 100L);

        plugin.runSync(() -> {
            Player player = Bukkit.getPlayer(uuid);
            if (player != null) config.send(player, "unlinked");
        });
        return removed;
    }

    /** Oyuncu girisinde adi gunceller ve cevrimdisi iken hak ettigi odulu verir. */
    public void handleJoin(UUID uuid, String name) {
        DatabaseManager db = plugin.getDatabaseManager();
        db.updateName(uuid, name);
        if (plugin.getConfigManager().getRewardCommand().isEmpty() || !db.hasPendingReward(uuid)) return;
        plugin.runSync(() -> {
            Player player = Bukkit.getPlayer(uuid);
            if (player != null) deliverPendingReward(player);
        });
    }

    /** Ana thread'de cagrilmalidir. */
    private void deliverPendingReward(Player player) {
        ConfigManager config = plugin.getConfigManager();
        String command = config.getRewardCommand();
        if (command.isEmpty()) return;
        if (!plugin.getDatabaseManager().claimPendingReward(player.getUniqueId(), player.getName())) return;

        command = command.replace("%player%", player.getName()).replace("%uuid%", player.getUniqueId().toString());
        boolean ok = false;
        try {
            ok = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
        } finally {
            if (!ok) plugin.getLogger().warning("Odul komutu calismadi, elle verin: /" + command);
        }
        if (ok) config.send(player, "reward-received");
    }

    /** v1.0'dan kalan, adi kaydedilmemis eslemeleri tamamlar. */
    public void fillMissingNames() {
        DatabaseManager db = plugin.getDatabaseManager();
        for (LinkedAccount account : db.getAllAccounts()) {
            if (account.mcName == null) {
                db.updateName(account.uuid, Bukkit.getOfflinePlayer(account.uuid).getName());
            }
        }
    }
}
