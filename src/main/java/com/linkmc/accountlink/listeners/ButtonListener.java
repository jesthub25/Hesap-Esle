package com.linkmc.accountlink.listeners;

import com.linkmc.accountlink.AccountLinkPlugin;
import com.linkmc.accountlink.managers.ConfigManager;
import com.linkmc.accountlink.managers.DatabaseManager.LinkedAccount;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.utils.MarkdownSanitizer;

import java.util.Collections;
import java.util.UUID;
import java.util.logging.Level;

public class ButtonListener extends ListenerAdapter {

    public static final String UNLINK_PREFIX = "unlink:";

    private final AccountLinkPlugin plugin;

    public ButtonListener(AccountLinkPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        String componentId = event.getComponentId();
        if (!componentId.startsWith(UNLINK_PREFIX)) return;

        UUID uuid;
        try {
            uuid = UUID.fromString(componentId.substring(UNLINK_PREFIX.length()));
        } catch (IllegalArgumentException e) {
            return;
        }

        // Discord 3 saniye icinde yanit bekler; DB islemi uzarsa etkilesim dusmesin
        event.deferReply(true).queue();
        ConfigManager config = plugin.getConfigManager();
        String answer;
        try {
            answer = unlink(event, uuid);
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, "Esleme kaldirilirken hata", e);
            answer = config.getDiscordMessage("error");
        }
        event.getHook().sendMessage(answer.trim().isEmpty() ? "\u2705" : answer).setEphemeral(true).queue();
    }

    private String unlink(ButtonInteractionEvent event, UUID uuid) {
        ConfigManager config = plugin.getConfigManager();
        LinkedAccount account = plugin.getDatabaseManager().getAccount(uuid);
        // Mesaj herkese acik kanalda; yalnizca hesabin sahibi kaldirabilir
        if (account == null || !account.discordId.equals(event.getUser().getId())) {
            return config.getDiscordMessage("not-your-link");
        }
        if (plugin.getLinkManager().unlink(uuid) == null) return config.getDiscordMessage("not-your-link");

        event.getMessage().editMessageComponents(Collections.emptyList()).queue(null, error -> { });
        String name = account.mcName != null ? account.mcName : "Bilinmiyor";
        return config.getDiscordMessage("unlink-success", "%player%", MarkdownSanitizer.escape(name));
    }
}
