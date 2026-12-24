package com.linkmc.accountlink.managers;

import com.linkmc.accountlink.AccountLinkPlugin;
import com.linkmc.accountlink.listeners.ButtonListener;
import com.linkmc.accountlink.managers.DatabaseManager.LinkResult;
import com.linkmc.accountlink.managers.DatabaseManager.LinkedAccount;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.UserSnowflake;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.events.guild.member.GuildMemberJoinEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.session.ShutdownEvent;
import net.dv8tion.jda.api.exceptions.ErrorHandler;
import net.dv8tion.jda.api.exceptions.InvalidTokenException;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.buttons.ButtonStyle;
import net.dv8tion.jda.api.requests.CloseCode;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.dv8tion.jda.api.utils.ChunkingFilter;
import net.dv8tion.jda.api.utils.MarkdownSanitizer;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public class DiscordBotManager extends ListenerAdapter {

    private static final int MAX_FAILED_CODES = 5;
    private static final long FAILED_CODE_WINDOW_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final AccountLinkPlugin plugin;
    /** Ayni uyariyi her senkronizasyonda tekrar yazmamak icin. */
    private final Set<String> warned = ConcurrentHashMap.newKeySet();
    private final Map<String, FailedCodes> failedCodes = new ConcurrentHashMap<>();

    private volatile JDA jda;
    private volatile boolean ready;
    private volatile String activeToken = "";
    private volatile boolean stopped;

    public DiscordBotManager(AccountLinkPlugin plugin) {
        this.plugin = plugin;
    }

    // ---------------------------------------------------------------
    //  Baglanti
    // ---------------------------------------------------------------

    public void connectAsync() {
        plugin.runAsync(this::connect);
    }

    private synchronized void connect() {
        String token = plugin.getConfigManager().getDiscordToken();
        // Onceki baglanma surerken reload yazildiysa gereksiz yere yeniden baglanma
        if (stopped || (ready && token.equals(activeToken))) return;
        disconnect();

        if (token.isEmpty()) {
            plugin.getLogger().severe("config.yml'de discord.token ayarlanmamis! "
                    + "Ayarlayip /hesapesle reload yazin.");
            return;
        }
        activeToken = token;
        try {
            JDA connecting = JDABuilder.createLight(token,
                            GatewayIntent.GUILD_MESSAGES,
                            GatewayIntent.MESSAGE_CONTENT,
                            GatewayIntent.GUILD_MEMBERS)
                    .setMemberCachePolicy(MemberCachePolicy.ALL)
                    .setChunkingFilter(ChunkingFilter.ALL)
                    .addEventListeners(this, new ButtonListener(plugin))
                    .build();
            jda = connecting;
            if (stopped) { // tam bu sirada sunucu kapandi
                connecting.shutdownNow();
                return;
            }
            connecting.awaitReady();
            ready = true;
            warned.clear();
            plugin.getLogger().info("Discord botu baglandi: " + connecting.getSelfUser().getName());
            checkSetup(connecting);
        } catch (InvalidTokenException e) {
            plugin.getLogger().severe("Discord token gecersiz! Duzeltip /hesapesle reload yazin.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IllegalStateException e) {
            // Baglanirken kapandi; nedeni onShutdown yazar
            if (!stopped) plugin.getLogger().severe("Discord botu baglanamadi: " + e.getMessage());
        } catch (Exception | LinkageError e) {
            plugin.getLogger().log(Level.SEVERE, "Discord botu baslatilamadi", e);
        }
    }

    /** Eksik ayarlari sessizce calismamak yerine acilista bildirir. */
    private void checkSetup(JDA current) {
        ConfigManager config = plugin.getConfigManager();
        String guildId = config.getDiscordGuildId();
        Guild guild = guildId.isEmpty() ? null : current.getGuildById(guildId);
        if (guild == null) {
            plugin.getLogger().severe("discord.guild-id hatali veya bot o sunucuda degil; roller verilemez!");
        } else if (!guild.getSelfMember().hasPermission(Permission.MANAGE_ROLES)) {
            plugin.getLogger().severe("Botun 'Rolleri Yonet' izni yok; roller verilemez!");
        }
        String channelId = config.getDiscordChannelId();
        if (channelId.isEmpty() || current.getGuildChannelById(channelId) == null) {
            plugin.getLogger().severe("discord.channel-id hatali veya bot kanali goremiyor; kodlar okunamaz!");
        }
    }

    @Override
    public void onShutdown(ShutdownEvent event) {
        if (event.getJDA() == jda) ready = false;
        if (event.getCloseCode() == CloseCode.DISALLOWED_INTENTS) {
            plugin.getLogger().severe("Discord Developer Portal > Bot sayfasinda 'SERVER MEMBERS INTENT' ve "
                    + "'MESSAGE CONTENT INTENT' acik olmali! Acip /hesapesle reload yazin.");
        }
    }

    public void reconnectIfNeeded() {
        JDA current = jda;
        if (ready && plugin.getConfigManager().getDiscordToken().equals(activeToken)) {
            warned.clear();
            plugin.runAsync(() -> checkSetup(current));
        } else {
            connectAsync();
        }
    }

    public boolean isReady() {
        return ready;
    }

    public void shutdown() {
        stopped = true;
        disconnect();
    }

    private void disconnect() {
        JDA old = jda;
        ready = false;
        jda = null;
        if (old == null) return;
        // Beklenmezse JDA thread'leri plugin sinif yukleyicisi kapandiktan sonra da calisir
        old.shutdown();
        try {
            if (!old.awaitShutdown(5, TimeUnit.SECONDS)) {
                old.shutdownNow();
                old.awaitShutdown(3, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            old.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    // ---------------------------------------------------------------
    //  Kod dogrulama
    // ---------------------------------------------------------------

    @Override
    public void onMessageReceived(MessageReceivedEvent event) {
        if (event.getAuthor().isBot() || event.isWebhookMessage() || !event.isFromGuild()) return;

        ConfigManager config = plugin.getConfigManager();
        if (!event.getChannel().getId().equals(config.getDiscordChannelId())) return;

        String code = event.getMessage().getContentRaw().trim().toUpperCase(Locale.ROOT);
        if (!looksLikeCode(code, config)) return;

        String discordId = event.getAuthor().getId();
        FailedCodes failures = failedCodes.get(discordId);
        if (failures != null && failures.isBlocked()) {
            reply(event.getMessage(), config.getDiscordMessage("too-many-attempts"), null);
            return;
        }

        try {
            handleCode(event, code, discordId);
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, "Esleme sirasinda hata", e);
            reply(event.getMessage(), config.getDiscordMessage("error"), null);
        }
    }

    static boolean looksLikeCode(String text, ConfigManager config) {
        if (text.length() != config.getCodeLength()) return false;
        String allowed = config.getCodeCharacters();
        for (int i = 0; i < text.length(); i++) {
            if (allowed.indexOf(text.charAt(i)) < 0) return false;
        }
        return true;
    }

    private void handleCode(MessageReceivedEvent event, String code, String discordId) {
        ConfigManager config = plugin.getConfigManager();
        String discordName = event.getAuthor().getName();

        LinkResult result = plugin.getLinkManager().link(code, discordId, discordName);
        switch (result.status) {
            case INVALID_CODE:
                registerFailure(discordId);
                reply(event.getMessage(), config.getDiscordMessage("invalid-code"), null);
                return;
            case DISCORD_ALREADY_LINKED:
                reply(event.getMessage(), config.getDiscordMessage("discord-already-linked"), null);
                return;
            case MINECRAFT_ALREADY_LINKED:
                reply(event.getMessage(), config.getDiscordMessage("minecraft-already-linked"), null);
                return;
            default:
                break;
        }

        failedCodes.remove(discordId);
        UUID uuid = result.uuid;
        LinkedAccount account = plugin.getDatabaseManager().getAccount(uuid);
        String mcName = account != null && account.mcName != null ? account.mcName : "Bilinmiyor";

        // Dogrulama rolu dahil tum roller buradan verilir
        plugin.runAsync(() -> plugin.getRoleSyncManager().syncPlayer(uuid));
        plugin.runAsync(() -> sendWebhook(mcName, discordName));

        reply(event.getMessage(), config.getDiscordMessage("link-success",
                "%player%", MarkdownSanitizer.escape(mcName),
                "%discord%", event.getAuthor().getAsMention()), uuid);
    }

    private void registerFailure(String discordId) {
        failedCodes.values().removeIf(FailedCodes::isOld);
        failedCodes.computeIfAbsent(discordId, id -> new FailedCodes()).count++;
    }

    /** Kod tahmin ederek baskasinin hesabina baglanmayi engeller. Yalnizca JDA event thread'inde degisir. */
    private static final class FailedCodes {
        private final long start = System.nanoTime();
        private volatile int count;

        boolean isOld()     { return System.nanoTime() - start > FAILED_CODE_WINDOW_NANOS; }
        boolean isBlocked() { return count >= MAX_FAILED_CODES && !isOld(); }
    }

    /** Sunucudan ayrilip donen esli uyenin rollerini hemen geri verir. */
    @Override
    public void onGuildMemberJoin(GuildMemberJoinEvent event) {
        if (!event.getGuild().getId().equals(plugin.getConfigManager().getDiscordGuildId())) return;
        String discordId = event.getUser().getId();
        plugin.runAsync(() -> {
            LinkedAccount account = plugin.getDatabaseManager().getAccountByDiscord(discordId);
            if (account != null) plugin.getRoleSyncManager().syncPlayer(account.uuid);
        });
    }

    // ---------------------------------------------------------------
    //  Mesaj ve buton
    // ---------------------------------------------------------------

    /** @param unlinkUuid null degilse mesaja eslemeyi kaldirma butonu eklenir */
    private void reply(Message message, String text, UUID unlinkUuid) {
        if (text.trim().isEmpty()) return;
        try {
            if (unlinkUuid == null) {
                message.reply(text).queue(null, this::replyFailed);
                return;
            }
            Button plain = buildUnlinkButton(unlinkUuid);
            Button button = withEmoji(plain);
            message.reply(text).setActionRow(button).queue(null, error -> {
                if (button.getEmoji() == null) {
                    replyFailed(error);
                    return;
                }
                // Discord gecersiz emojide tum mesaji reddeder; emojisiz tekrar dene
                plugin.getLogger().warning("discord.button.emoji kabul edilmedi, emojisiz gonderiliyor.");
                message.reply(text).setActionRow(plain).queue(null, this::replyFailed);
            });
        } catch (RuntimeException e) { // or. kanala yazma izni yok
            replyFailed(e);
        }
    }

    private void replyFailed(Throwable error) {
        plugin.getLogger().warning("Discord mesaji gonderilemedi: " + error.getMessage());
    }

    private Button buildUnlinkButton(UUID uuid) {
        ConfigManager config = plugin.getConfigManager();
        ButtonStyle style;
        switch (config.getButtonColor()) {
            case "PRIMARY":   style = ButtonStyle.PRIMARY;   break;
            case "SUCCESS":   style = ButtonStyle.SUCCESS;   break;
            case "SECONDARY": style = ButtonStyle.SECONDARY; break;
            default:          style = ButtonStyle.DANGER;    break;
        }
        return Button.of(style, ButtonListener.UNLINK_PREFIX + uuid, config.getButtonLabel());
    }

    private Button withEmoji(Button button) {
        String emoji = plugin.getConfigManager().getButtonEmoji();
        // fromFormatted hem unicode hem <:ad:id> sunucu emojisini tanir
        return emoji.isEmpty() ? button : button.withEmoji(Emoji.fromFormatted(emoji));
    }

    // ---------------------------------------------------------------
    //  Webhook
    // ---------------------------------------------------------------

    static String buildWebhookJson(String avatar, String mcName, String discordName) {
        DataObject body = DataObject.empty()
                .put("username", "AccountLink")
                .put("embeds", DataArray.empty().add(DataObject.empty()
                        .put("title", "\u2705 Hesap Esleme")
                        .put("description", "**MC:** " + MarkdownSanitizer.escape(mcName)
                                + "\n**DC:** " + MarkdownSanitizer.escape(discordName))
                        .put("color", 65280)
                        .put("timestamp", Instant.now().toString())));
        if (!avatar.isEmpty()) body.put("avatar_url", avatar);
        return body.toString();
    }

    private void sendWebhook(String mcName, String discordName) {
        ConfigManager config = plugin.getConfigManager();
        String url = config.getWebhookUrl();
        if (!config.isWebhookEnabled() || url.isEmpty()) return;

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("User-Agent", "AccountLink");
            conn.setDoOutput(true);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(buildWebhookJson(config.getWebhookAvatar(), mcName, discordName)
                        .getBytes(StandardCharsets.UTF_8));
            }
            int status = conn.getResponseCode();
            if (status >= 300) plugin.getLogger().warning("Webhook reddedildi: HTTP " + status);
        } catch (Exception e) {
            // Mesaj URL'yi (gizli webhook token'i) icerebilir, yalnizca tur yazilir
            plugin.getLogger().warning("Webhook gonderilemedi: " + e.getClass().getSimpleName());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ---------------------------------------------------------------
    //  Roller
    // ---------------------------------------------------------------

    private Guild getGuild() {
        JDA current = jda;
        String guildId = plugin.getConfigManager().getDiscordGuildId();
        return current == null || !ready || guildId.isEmpty() ? null : current.getGuildById(guildId);
    }

    /** Tum uyeler onbellekte tutuldugu icin istek atmadan cevaplar. */
    public boolean isGuildMember(String discordId) {
        Guild guild = getGuild();
        return guild != null && guild.getMemberById(discordId) != null;
    }

    /** Yalnizca gercekten degisecek roller icin istek atar. Bos ID'ler yok sayilir. */
    public void updateRoles(String discordId, Collection<String> add, Collection<String> remove) {
        Guild guild = getGuild();
        if (guild == null) return;
        Member member = guild.getMemberById(discordId);
        if (member == null) return; // sunucudan ayrilmis

        for (String roleId : add) {
            Role role = findRole(guild, roleId);
            if (role != null && !member.getRoles().contains(role)) {
                queueRole(guild.addRoleToMember(UserSnowflake.fromId(discordId), role), role);
            }
        }
        for (String roleId : remove) {
            Role role = findRole(guild, roleId);
            if (role != null && member.getRoles().contains(role)) {
                queueRole(guild.removeRoleFromMember(UserSnowflake.fromId(discordId), role), role);
            }
        }
    }

    /** Rol yoksa veya bot yonetemiyorsa bir kez uyarip null doner. */
    private Role findRole(Guild guild, String roleId) {
        if (roleId.isEmpty()) return null;
        Role role = guild.getRoleById(roleId);
        if (role == null) {
            warnOnce(roleId, "Discord rolu bulunamadi: " + roleId);
            return null;
        }
        if (role.isManaged() || role.isPublicRole()) {
            warnOnce(roleId, "'" + role.getName() + "' rolu Discord tarafindan yonetiliyor, bot veremez.");
            return null;
        }
        Member self = guild.getSelfMember();
        if (!self.hasPermission(Permission.MANAGE_ROLES) || !self.canInteract(role)) {
            warnOnce(roleId, "Bot '" + role.getName() + "' rolunu yonetemiyor. 'Rolleri Yonet' iznini verin ve "
                    + "botun rolunu bu rolun ustune tasiyin.");
            return null;
        }
        return role;
    }

    private void queueRole(AuditableRestAction<Void> action, Role role) {
        action.reason("AccountLink").queue(null, new ErrorHandler(error ->
                plugin.getLogger().warning("'" + role.getName() + "' rolu guncellenemedi: " + error.getMessage()))
                .ignore(ErrorResponse.UNKNOWN_MEMBER));
    }

    private void warnOnce(String key, String message) {
        if (warned.add(key)) plugin.getLogger().warning(message);
    }
}
