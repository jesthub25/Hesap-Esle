package com.linkmc.accountlink.managers;

import com.linkmc.accountlink.AccountLinkPlugin;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * config.yml erisimi. Ayarlar async thread'lerden de okundugu icin config referansi volatile
 * tutulur ve yalnizca tamamen yuklendikten sonra degistirilir.
 */
public class ConfigManager {

    private static final String DEFAULT_CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final Pattern SNOWFLAKE = Pattern.compile("\\d{15,20}");
    private static final Pattern DURATION = Pattern.compile("(\\d{1,9})([smhdw]?)");

    private final AccountLinkPlugin plugin;
    private volatile FileConfiguration cfg;
    private volatile Map<String, RoleInfo> roleMapping = Collections.emptyMap();

    public ConfigManager(AccountLinkPlugin plugin) {
        this.plugin = plugin;
        apply();
    }

    /**
     * @return config.yml okunamiyorsa false; bu durumda eski ayarlar korunur
     */
    public boolean reload() {
        File file = new File(plugin.getDataFolder(), "config.yml");
        if (file.exists()) {
            // reloadConfig() bozuk dosyada sessizce varsayilanlara doner; once dogrula
            try {
                new YamlConfiguration().load(file);
            } catch (IOException | InvalidConfigurationException e) {
                plugin.getLogger().severe("config.yml okunamadi, eski ayarlar korunuyor: " + e.getMessage());
                return false;
            }
        } else {
            plugin.saveDefaultConfig();
        }
        plugin.reloadConfig();
        apply();
        return true;
    }

    private void apply() {
        this.cfg = plugin.getConfig();
        this.roleMapping = loadRoleMapping();
    }

    // ---------------------------------------------------------------
    //  Discord
    // ---------------------------------------------------------------

    /** Ayarlanmamissa bos doner. */
    public String getDiscordToken() {
        String token = string("discord.token").trim();
        return token.equals("BOT_TOKEN_BURAYA") ? "" : token;
    }

    public String getDiscordGuildId()     { return snowflake("discord.guild-id"); }
    public String getDiscordChannelId()   { return snowflake("discord.channel-id"); }
    public String getVerificationRoleId() { return snowflake("discord.verification-role-id"); }

    public String getButtonLabel() {
        String label = string("discord.button.label").trim();
        if (label.isEmpty()) return "Eslemeyi Kaldir";
        return label.length() > 80 ? label.substring(0, 80) : label; // Discord siniri
    }

    public String getButtonColor() { return string("discord.button.color").trim().toUpperCase(Locale.ROOT); }
    public String getButtonEmoji() { return string("discord.button.emoji").trim(); }

    public boolean isWebhookEnabled() { return cfg.getBoolean("webhook.enabled", false); }
    public String getWebhookUrl()     { return string("webhook.url").trim(); }
    public String getWebhookAvatar()  { return string("webhook.avatar-url").trim(); }

    // ---------------------------------------------------------------
    //  Kod
    // ---------------------------------------------------------------

    public int getCodeLength() {
        return Math.max(4, Math.min(32, cfg.getInt("code.length", 6)));
    }

    public int getCodeExpireMinutes() {
        return Math.max(1, cfg.getInt("code.expire-minutes", 5));
    }

    /** Buyuk harfe cevrilmis, tekrarsiz karakter kumesi. */
    public String getCodeCharacters() {
        Set<Character> unique = new LinkedHashSet<>();
        for (char c : string("code.characters").toUpperCase(Locale.ROOT).toCharArray()) {
            if (!Character.isWhitespace(c)) unique.add(c);
        }
        if (unique.size() < 10) return DEFAULT_CODE_CHARS; // tahmin edilebilir kod uretme
        StringBuilder sb = new StringBuilder(unique.size());
        for (char c : unique) sb.append(c);
        return sb.toString();
    }

    // ---------------------------------------------------------------
    //  Rol eslestirme
    // ---------------------------------------------------------------

    /** LuckPerms grup adi (kucuk harf) -> rol. Role-id'si bos veya hatali olanlar yer almaz. */
    public Map<String, RoleInfo> getRoleMapping() {
        return roleMapping;
    }

    private Map<String, RoleInfo> loadRoleMapping() {
        Map<String, RoleInfo> mapping = new LinkedHashMap<>();
        ConfigurationSection section = cfg.getConfigurationSection("role-mapping");
        if (section != null) {
            for (String key : section.getKeys(false)) {
                ConfigurationSection role = section.getConfigurationSection(key);
                if (role == null) continue;
                String path = "role-mapping." + key;
                String roleId = snowflake(path + ".role-id");
                if (roleId.isEmpty()) continue;
                long seconds = parseDuration(role.getString("duration", "0"));
                if (seconds < 0) {
                    // Hatali sureyi sonsuz saymak yerine eslestirmeyi devre disi birak
                    plugin.getLogger().warning("config.yml: " + path + ".duration gecersiz ('"
                            + role.getString("duration") + "'), bu grup atlandi. Ornek: 30d, 2h, 30m, 0");
                    continue;
                }
                mapping.put(key.toLowerCase(Locale.ROOT), new RoleInfo(roleId, seconds));
            }
        }
        return Collections.unmodifiableMap(mapping);
    }

    /** Saniye cinsinden sure; 0 = sonsuz, -1 = gecersiz. */
    static long parseDuration(String duration) {
        if (duration == null || duration.trim().isEmpty()) return 0L;
        Matcher m = DURATION.matcher(duration.trim().toLowerCase(Locale.ROOT));
        if (!m.matches()) return -1L;
        long value = Long.parseLong(m.group(1));
        switch (m.group(2)) {
            case "w": return TimeUnit.DAYS.toSeconds(value * 7);
            case "d": return TimeUnit.DAYS.toSeconds(value);
            case "h": return TimeUnit.HOURS.toSeconds(value);
            case "m": return TimeUnit.MINUTES.toSeconds(value);
            default:  return value;
        }
    }

    // ---------------------------------------------------------------
    //  Senkronizasyon / odul
    // ---------------------------------------------------------------

    public int getSyncInterval()          { return Math.max(10, cfg.getInt("sync.interval-seconds", 30)); }
    public int getOfflineSyncInterval()   { return Math.max(30, cfg.getInt("sync.offline-interval-seconds", 300)); }
    public int getTempRoleCheckInterval() { return Math.max(10, cfg.getInt("sync.temp-role-check-interval", 60)); }
    public boolean removeRolesWhenUnlinked() { return cfg.getBoolean("sync.remove-roles-when-unlinked", true); }
    public boolean syncOnJoin()           { return cfg.getBoolean("sync.sync-on-join", true); }

    /** Bastaki "/" temizlenir; ayarlanmamissa bos doner. */
    public String getRewardCommand() {
        String cmd = string("reward-command").trim();
        return cmd.startsWith("/") ? cmd.substring(1) : cmd;
    }

    // ---------------------------------------------------------------
    //  Mesajlar
    // ---------------------------------------------------------------

    /** messages.* anahtarini okur, renk kodlarini cevirir. Yer tutucular: "%ad%", deger, ... */
    public String getMessage(String key, String... placeholders) {
        return ChatColor.translateAlternateColorCodes('&', replace(raw("messages." + key), placeholders));
    }

    /** Oyuncuya/konsola prefix ile mesaj yollar. Config'te bos birakilan mesaj gonderilmez. */
    public void send(CommandSender target, String key, String... placeholders) {
        String message = getMessage(key, placeholders);
        if (!message.isEmpty()) target.sendMessage(getMessage("prefix") + message);
    }

    /** discord-messages.* anahtarini okur (renk kodu cevrilmez). */
    public String getDiscordMessage(String key, String... placeholders) {
        return replace(raw("discord-messages." + key), placeholders);
    }

    private String raw(String path) {
        // Varsayilan parametresiz getString, eksik anahtari jar icindeki config.yml'den tamamlar
        String value = cfg.getString(path);
        return value != null ? value : "Mesaj eksik: " + path;
    }

    private static String replace(String text, String... placeholders) {
        for (int i = 0; i + 1 < placeholders.length; i += 2) {
            text = text.replace(placeholders[i], placeholders[i + 1] != null ? placeholders[i + 1] : "?");
        }
        return text;
    }

    private String string(String path) {
        String value = cfg.getString(path);
        return value != null ? value : "";
    }

    /** Gecerli bir Discord ID degilse bos doner (JDA hatali ID'de exception firlatir). */
    private String snowflake(String path) {
        String id = string(path).trim();
        return SNOWFLAKE.matcher(id).matches() ? id : "";
    }

    public static final class RoleInfo {
        private final String roleId;
        private final long durationSeconds;

        public RoleInfo(String roleId, long durationSeconds) {
            this.roleId = roleId;
            this.durationSeconds = durationSeconds;
        }

        public String getRoleId()        { return roleId; }
        public long getDurationSeconds() { return durationSeconds; }
        public boolean isTemporary()     { return durationSeconds > 0; }
    }
}
