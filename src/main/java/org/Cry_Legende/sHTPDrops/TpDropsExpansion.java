package org.Cry_Legende.sHTPDrops;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

/**
 * %shtpdrops_status% : locked sans la permission shtpdrops.use (quête pas encore finie), sinon enabled ou disabled
 * selon le choix du joueur (/tpdrops). Classe chargée seulement si PlaceholderAPI est là.
 */
final class TpDropsExpansion extends PlaceholderExpansion {

    private final SHTPDrops plugin;

    private TpDropsExpansion(SHTPDrops plugin) {
        this.plugin = plugin;
    }

    /** Enregistre les placeholders et rend de quoi les retirer. */
    static Runnable register(SHTPDrops plugin) {
        TpDropsExpansion expansion = new TpDropsExpansion(plugin);
        expansion.register();
        return () -> {
            if (expansion.isRegistered()) {
                expansion.unregister();
            }
        };
    }

    @Override
    public @NotNull String getIdentifier() {
        return "shtpdrops";
    }

    @Override
    public @NotNull String getAuthor() {
        return "Cry_Legende";
    }

    @Override
    public @NotNull String getVersion() {
        return plugin.getPluginMeta().getVersion();
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onRequest(OfflinePlayer offline, @NotNull String params) {
        Player player = offline == null ? null : offline.getPlayer();
        if (player == null) {
            return "";
        }
        return params.equalsIgnoreCase("status") ? plugin.status(player) : null;
    }
}
