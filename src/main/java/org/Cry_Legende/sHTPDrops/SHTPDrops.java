package org.Cry_Legende.sHTPDrops;

import net.kyori.adventure.text.Component;
import org.Cry_Legende.sHTPDrops.network.NetworkLink;
import org.Cry_Legende.sHTPDrops.network.NetworkPreferences;
import org.Cry_Legende.sHTPDrops.network.PreferencesDatabase;
import org.Cry_Legende.sHTPDrops.network.ShNetworkLink;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.block.ShulkerBox;
import org.bukkit.inventory.Inventory;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.java.JavaPlugin;

import org.jetbrains.annotations.Nullable;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.stream.Collectors;

public class SHTPDrops extends JavaPlugin implements Listener, CommandExecutor {
    // --- API Fields ---
    private static SHTPDrops instance;
    private SHTPDropsAPI api;

    // --- Core Fields ---
    // Remplacés d'un bloc par /shtpdrops reload : lus par les threads des mondes et par l'API des autres plugins
    private volatile Set<Material> blacklist;
    private volatile Set<String> worldBlacklist;
    private final Map<UUID, Boolean> playerPreferences = new ConcurrentHashMap<>();
    private File preferencesFile;
    private PreferencesFichier preferencesStore;
    // Non nul seulement avec SHNetwork : les préférences vivent alors dans la base partagée
    private NetworkPreferences network;
    private volatile YamlConfiguration messages;
    // config.yml lu par FichierConfig : complété des options nouvelles du jar, valeurs du jar par défaut
    private volatile YamlConfiguration config = new YamlConfiguration();
    // Délai minimal entre deux messages « inventaire plein » à un même joueur, en millisecondes
    private volatile long inventoryFullDelayMillis = 15000L;
    // Section reseau de config.yml au démarrage : elle ne se relit pas à chaud
    private String networkSignature;
    // Écrit depuis les threads des mondes (mort d'un mob) et du thread principal (déconnexion) : map concurrente
    private final Map<UUID, Long> lastInventoryFullMessage = new ConcurrentHashMap<>();
    /** Vrai sur le fil qui pose le reste d'un drop aux pieds du joueur : cet objet n'est pas un drop indirect. */
    private final ThreadLocal<Boolean> droppingRest = ThreadLocal.withInitial(() -> Boolean.FALSE);
    // Fil principal du serveur : seul à toucher l'inventaire d'un joueur, les fils des régions lui passent la main
    private volatile Thread mainThread;
    // Drops pris sur le fil d'une région, remis sur le fil principal (une tâche par tick, vidée aussi à l'arrêt)
    private final RemisesDifferees remises = new RemisesDifferees(this::isEnabled,
        tache -> Bukkit.getScheduler().runTask(this, tache),
        e -> getLogger().log(Level.WARNING, "Remise de drops en échec", e));
    // Retire %shtpdrops_status% à l'arrêt ; nul sans PlaceholderAPI
    private Runnable unregisterPlaceholders;
    // Remplacés d'un bloc par /shtpdrops reload, lus par les threads des mondes
    private volatile IndirectSettings indirect;
    private volatile PickupSound pickupSound;

    /** Son joué au joueur quand un drop arrive dans son inventaire ; sound nul = aucun son. */
    private record PickupSound(Sound sound, float volume, float pitch) {
    }

    public static SHTPDropsAPI getApi() {
        return instance != null ? instance.api : null;
    }

    @Override
    public void onEnable() {
        // Un chargement à chaud (plugman load) n'enregistre pas les permissions de plugin.yml : on les déclare ici
        org.bukkit.plugin.PluginManager pluginManager = getServer().getPluginManager();
        for (org.bukkit.permissions.Permission permission : getPluginMeta().getPermissions()) {
            if (pluginManager.getPermission(permission.getName()) == null) {
                pluginManager.addPermission(permission);
            }
        }
        instance = this;
        mainThread = Thread.currentThread();
        this.api = new SHTPDropsAPI(this);

        try {
            config = readConfig();
        } catch (IOException | InvalidConfigurationException e) {
            getLogger().log(Level.SEVERE, "config.yml illisible, valeurs du jar utilisées : " + readError(e));
            config = jarDefaults("config.yml");
        }
        this.blacklist = loadBlacklist();
        this.worldBlacklist = Set.copyOf(config.getStringList("worldBlacklist"));
        loadDropSettings();
        networkSignature = networkSignature();
        setupPreferencesFile();
        migrateLegacyMessages();
        try {
            messages = readMessages();
        } catch (IOException | InvalidConfigurationException e) {
            getLogger().log(Level.SEVERE, "messages.yml illisible, textes du jar utilisés : " + readError(e));
            messages = jarDefaults("messages.yml");
        }
        enableNetwork();
        // Avec le mode réseau, la base fait foi : le fichier local n'est lu que par /tpdrops import
        if (network == null) {
            loadPlayerPreferences();
        }
        getServer().getPluginManager().registerEvents(this, this);
        // onEnable tourne sur le fil principal, celui où l'inventaire d'un joueur se touche sans risque
        getServer().getPluginManager().registerEvents(new IndirectDropsListener(this, mainThread), this);
        this.getCommand("tpdrops").setExecutor(this);
        AdminCommand admin = new AdminCommand(this);
        this.getCommand("shtpdrops").setExecutor(admin);
        this.getCommand("shtpdrops").setTabCompleter(admin);
        if (pluginManager.isPluginEnabled("PlaceholderAPI")) {
            unregisterPlaceholders = TpDropsExpansion.register(this);
        }
    }

    @Override
    public void onDisable() {
        // Drops du dernier tick pas encore remis : les joueurs sont encore connectés quand les plugins s'arrêtent
        remises.vider();
        if (unregisterPlaceholders != null) {
            unregisterPlaceholders.run();
            unregisterPlaceholders = null;
        }
        if (network != null) {
            network.stop();
        } else {
            // Le scheduler refuse les tâches d'un plugin en cours d'arrêt : écriture finale synchrone
            preferencesStore.ecrire(new HashMap<>(this.playerPreferences), preferencesStore.nouvelleVersion());
        }
        instance = null;
    }

    /**
     * Passe en mode réseau si SHNetwork est installé et 'reseau.actif' est vrai. Les classes qui touchent à SHNetwork
     * ne sont chargées qu'ici : sans lui, le plugin se comporte exactement comme avant.
     */
    private void enableNetwork() {
        if (!config.getBoolean("reseau.actif", true)) return;
        if (!Bukkit.getPluginManager().isPluginEnabled("SHNetwork")) return;
        PreferencesDatabase db = null;
        try {
            NetworkLink link = ShNetworkLink.open();
            db = new PreferencesDatabase(
                config.getString("reseau.base-de-donnees.url"),
                config.getString("reseau.base-de-donnees.utilisateur"),
                config.getString("reseau.base-de-donnees.mot-de-passe"),
                Math.max(250, config.getInt("reseau.base-de-donnees.delai-ms", 3000)));
            db.createTable();
            Duration wait = Duration.ofSeconds(Math.max(1, config.getInt("reseau.attente-max-secondes", 10)));
            NetworkPreferences net = new NetworkPreferences(this, playerPreferences, db, link, wait);
            net.start();
            network = net;
            getLogger().info("SHNetwork détecté : les préférences des joueurs sont partagées entre les serveurs (base partagée).");
        } catch (Exception | LinkageError e) {
            if (db != null) db.close();
            getLogger().log(Level.SEVERE, "SHNetwork présent mais inutilisable, préférences locales à ce serveur : " + e);
        }
    }

    /** Textes qui étaient dans config.yml et sont maintenant dans messages.yml (mêmes noms de clés). */
    private static final List<String> LEGACY_MESSAGES = List.of(
        "enabledMessage", "disabledMessage", "noPermissionMessage", "inventoryFullMessage");

    /**
     * Reprend dans messages.yml les textes encore écrits dans config.yml, pour garder ceux du serveur : un messages.yml
     * créé maintenant reçoit tous les textes de config.yml, un messages.yml existant reçoit ceux qui lui manquent.
     * config.yml n'est plus lu ensuite pour ces textes.
     */
    private void migrateLegacyMessages() {
        File file = new File(getDataFolder(), "messages.yml");
        boolean created = !file.exists();
        if (created) saveResource("messages.yml", false);
        try {
            List<String> lines = new ArrayList<>(Files.readAllLines(file.toPath(), StandardCharsets.UTF_8));
            boolean changed = false;
            for (String key : LEGACY_MESSAGES) {
                String text = config.getString(key);
                if (text == null) continue;
                String line = key + ": \"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
                int index = -1;
                for (int i = 0; i < lines.size(); i++) {
                    if (lines.get(i).startsWith(key + ":")) index = i;
                }
                if (index < 0) {
                    lines.add(line);
                    changed = true;
                } else if (created) {
                    lines.set(index, line);
                    changed = true;
                }
            }
            if (changed) Files.write(file.toPath(), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            getLogger().log(Level.WARNING, "Textes de config.yml non repris dans messages.yml : " + e.getMessage());
        }
    }

    /**
     * config.yml, complété des options nouvelles du jar, avec les valeurs du jar pour toute clé absente. Les listes de
     * matériaux, de mondes et d'entités sont celles du serveur : celles du jar n'y sont jamais ajoutées.
     */
    private YamlConfiguration readConfig() throws IOException, InvalidConfigurationException {
        return FichierConfig.charger(this, "config.yml", "blacklist", "worldBlacklist", "drops-indirects.entites-bloc");
    }

    /** messages.yml, complété des textes nouveaux du jar, avec les valeurs du jar pour toute clé absente. */
    private YamlConfiguration readMessages() throws IOException, InvalidConfigurationException {
        return FichierConfig.charger(this, "messages.yml");
    }

    /** Fichier vide qui prend toutes ses valeurs dans celui du jar (fichier du serveur illisible). */
    private YamlConfiguration jarDefaults(String name) {
        YamlConfiguration empty = new YamlConfiguration();
        try (InputStreamReader defaults = new InputStreamReader(Objects.requireNonNull(getResource(name)), StandardCharsets.UTF_8)) {
            empty.setDefaults(YamlConfiguration.loadConfiguration(defaults));
        } catch (Exception e) {
            getLogger().log(Level.WARNING, name + " de référence illisible : " + e.getMessage());
        }
        return empty;
    }

    /** Cause d'une erreur de lecture sur une ligne, sans le nom du fichier ajouté par FichierConfig. */
    private static String readError(Exception e) {
        Throwable cause = e instanceof InvalidConfigurationException && e.getCause() instanceof InvalidConfigurationException
            ? e.getCause() : e;
        return String.valueOf(cause.getMessage()).replaceAll("\\s+", " ").trim();
    }

    /** Texte de messages.yml, couleurs appliquées. */
    private Component getMessage(String key) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(rawMessage(key));
    }

    /** Texte de messages.yml sans couleurs appliquées ; chaque paire de {@code values} remplace {nom} par sa valeur. */
    String rawMessage(String key, String... values) {
        // getString(key) et non getString(key, défaut) : seul le premier reprend le texte livré avec le jar
        String text = messages.getString(key);
        if (text == null) text = key;
        for (int i = 0; i + 1 < values.length; i += 2) {
            text = text.replace("{" + values[i] + "}", values[i + 1]);
        }
        return text;
    }

    void sendMessage(CommandSender to, String key, String... values) {
        to.sendMessage(LegacyComponentSerializer.legacyAmpersand().deserialize(rawMessage(key, values)));
    }

    private String networkSignature() {
        return String.valueOf(config.getConfigurationSection("reseau") == null
            ? "" : config.getConfigurationSection("reseau").getValues(true));
    }

    /**
     * /shtpdrops reload : relit config.yml et messages.yml. Un fichier illisible ne change rien. preferences.json et la
     * base ne sont pas touchés ; la section reseau ne se relit qu'au démarrage.
     */
    void reload(CommandSender sender) {
        YamlConfiguration newConfig;
        YamlConfiguration newMessages;
        String name = "config.yml";
        try {
            newConfig = readConfig();
            name = "messages.yml";
            newMessages = readMessages();
        } catch (IOException | InvalidConfigurationException e) {
            String error = readError(e);
            getLogger().warning(name + " illisible, configuration inchangée : " + error);
            sendMessage(sender, "reload-error", "file", name, "error", error);
            return;
        }
        config = newConfig;
        blacklist = loadBlacklist();
        worldBlacklist = Set.copyOf(config.getStringList("worldBlacklist"));
        loadDropSettings();
        messages = newMessages;
        sendMessage(sender, "reload-done", "blocks", String.valueOf(blacklist.size()), "worlds", String.valueOf(worldBlacklist.size()));
        if (!networkSignature().equals(networkSignature)) {
            sendMessage(sender, "reload-restart");
        }
    }

    /** /shtpdrops info : pourquoi le ramassage automatique est actif ou non pour un joueur en ligne. */
    void showInfo(CommandSender sender, String name) {
        Player target = Bukkit.getPlayerExact(name);
        if (target == null) {
            sendMessage(sender, "player-not-found", "player", name);
            return;
        }
        String ok = rawMessage("info-ok");
        String blocked = rawMessage("info-blocked");
        boolean permission = hasPermission(target);
        boolean preference = playerPreferences.getOrDefault(target.getUniqueId(), true);
        boolean creative = target.getGameMode() == GameMode.CREATIVE;
        boolean worldBlocked = worldBlacklist.contains(target.getWorld().getName());
        sendMessage(sender, "info-header", "player", target.getName());
        sendMessage(sender, "info-permission", "value", permission ? ok : blocked);
        sendMessage(sender, "info-preference", "value", preference ? ok : blocked);
        sendMessage(sender, "info-gamemode", "value", creative ? blocked : ok);
        sendMessage(sender, "info-world", "world", target.getWorld().getName(), "value", worldBlocked ? blocked : ok);
        sendMessage(sender, "info-result", "value",
            rawMessage(permission && preference && !creative && !worldBlocked ? "info-active" : "info-inactive"));
    }

    /** /shtpdrops import (aussi /tpdrops import) : reprend preferences.json dans la base partagée (une fois, sans écraser ce qui y est déjà). */
    void importPreferences(CommandSender sender) {
        if (network == null) {
            sender.sendMessage(getMessage("reseau-inactif"));
            return;
        }
        network.importFile(preferencesFile.toPath(), (counts, error) -> {
            if (error != null) {
                sender.sendMessage(LegacyComponentSerializer.legacyAmpersand().deserialize(
                    rawMessage("reseau-import-erreur").replace("%erreur%", error)));
            } else {
                sender.sendMessage(LegacyComponentSerializer.legacyAmpersand().deserialize(
                    rawMessage("reseau-import")
                        .replace("%ajoutes%", String.valueOf(counts[0]))
                        .replace("%deja%", String.valueOf(counts[1]))));
            }
        });
    }

    private boolean hasPermission(Player player) {
        return player.hasPermission("shtpdrops.use");
    }

    /**
     * Valeur de %shtpdrops_status% : locked sans la permission shtpdrops.use, sinon enabled ou disabled selon le
     * choix du joueur (/tpdrops), quels que soient son monde et son mode de jeu.
     */
    String status(Player player) {
        if (!hasPermission(player)) return "locked";
        return playerPreferences.getOrDefault(player.getUniqueId(), true) ? "enabled" : "disabled";
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        // Nettoyer le cache du message d'inventaire plein pour le joueur qui se déconnecte
        lastInventoryFullMessage.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntityDeath(EntityDeathEvent event) {
        if (event.isCancelled() || !(event.getEntity() instanceof LivingEntity)) return;

        LivingEntity entity = event.getEntity();
        Player killer = entity.getKiller();

        if (killer != null && !(entity instanceof Player) && shouldHandleLoot(killer)) {
            if (isMainThread()) {
                List<ItemStack> drops = new ArrayList<>(event.getDrops());
                event.getDrops().clear();
                for (ItemStack drop : drops) {
                    ItemStack rest = store(killer.getInventory(), drop);
                    if (rest != null) {
                        dropAtFeet(killer, rest);
                    }
                }
            } else {
                // Fil d'une région : l'inventaire du joueur ne se touche que sur le fil principal, au tick suivant
                List<ItemStack> copies = new ArrayList<>(event.getDrops().size());
                for (ItemStack drop : event.getDrops()) {
                    if (drop != null && !drop.isEmpty()) {
                        copies.add(drop.clone());
                    }
                }
                UUID killerId = killer.getUniqueId();
                Location spot = entity.getLocation();
                // Plugin en cours d'arrêt : le butin reste à l'événement et tombe comme en vanilla
                if (later(() -> {
                    for (ItemStack copy : copies) {
                        giveLater(killerId, copy, spot, false);
                    }
                })) {
                    event.getDrops().clear();
                }
            }
        }
    }

    private boolean shouldHandleLoot(Player player) {
        return hasPermission(player) &&
            player.getGameMode() != GameMode.CREATIVE &&
            !worldBlacklist.contains(player.getWorld().getName()) &&
            playerPreferences.getOrDefault(player.getUniqueId(), true);
    }

    /**
     * Le contenu d'un conteneur cassé tombe au sol, comme en vanilla ; le bloc lui-même suit la casse normale
     * et son objet arrive dans l'inventaire par {@link #onBlockDropItem}. La casse n'est pas annulée : les
     * autres plugins (niveau d'île, métiers, journaux) la voient. Une boîte de Shulker garde son contenu
     * dans son objet. Au dernier moment (MONITOR) : un plugin qui refuserait la casse après nous ne laisse pas le
     * conteneur vidé au sol.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        Block block = event.getBlock();

        if (shouldCancelEvent(player, block.getType())) return;

        // Un seul getState(false) : pas de copie de l'état du bloc pour chaque bloc cassé, conteneur ou non
        BlockState state = block.getState(false);
        if (!(state instanceof Container container) || state instanceof ShulkerBox) return;

        // Coffre double : seule la moitié cassée se vide
        Inventory inventory = state instanceof Chest chest ? chest.getBlockInventory() : container.getInventory();
        Location location = block.getLocation();
        for (ItemStack item : inventory.getContents()) {
            if (item != null && !item.isEmpty()) {
                block.getWorld().dropItemNaturally(location, item.clone());
            }
        }
        inventory.clear();
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBlockDropItem(BlockDropItemEvent event) {
        if (event.isCancelled()) return;

        Player player = event.getPlayer();
        Material type = event.getBlockState().getType();

        if (shouldCancelEvent(player, type)) return;

        if (isMainThread()) {
            event.setCancelled(true);
            for (Item drop : event.getItems()) {
                ItemStack rest = store(player.getInventory(), drop.getItemStack());
                if (rest != null) {
                    dropAtFeet(player, rest);
                } else {
                    playPickupSound(player);
                }
            }
        } else {
            // Fil d'une région : l'inventaire du joueur ne se touche que sur le fil principal, au tick suivant
            List<ItemStack> copies = new ArrayList<>(event.getItems().size());
            for (Item drop : event.getItems()) {
                ItemStack stack = drop.getItemStack();
                if (!stack.isEmpty()) {
                    copies.add(stack.clone());
                }
            }
            UUID playerId = player.getUniqueId();
            Location spot = event.getBlock().getLocation();
            // Plugin en cours d'arrêt : l'événement n'est pas annulé, le jeu lâche les drops
            if (later(() -> {
                for (ItemStack copy : copies) {
                    giveLater(playerId, copy, spot, true);
                }
            })) {
                event.setCancelled(true);
            }
        }
    }

    public boolean shouldCancelEvent(Player player, @Nullable Material type) {
        if (type != null && blacklist.contains(type)) {
            return true;
        }
        return !hasPermission(player) ||
            player.getGameMode() == GameMode.CREATIVE ||
            worldBlacklist.contains(player.getWorld().getName()) ||
            !playerPreferences.getOrDefault(player.getUniqueId(), true);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        // Ancien nom de /shtpdrops import (la console et ceux qui ont shtpdrops.admin.import)
        if (cmd.getName().equalsIgnoreCase("tpdrops") && args.length > 0 && args[0].equalsIgnoreCase("import")
            && AdminCommand.canUse(sender, "import")) {
            importPreferences(sender);
            return true;
        }
        if (cmd.getName().equalsIgnoreCase("tpdrops") && sender instanceof Player) {
            Player player = (Player) sender;
            if (!hasPermission(player)) {
                player.sendMessage(getMessage("noPermissionMessage"));
                return true;
            }
            UUID playerId = player.getUniqueId();
            boolean isCurrentlyEnabled = playerPreferences.getOrDefault(playerId, true);

            // On inverse l'état actuel
            setPlayerPreference(playerId, !isCurrentlyEnabled);

            String messageKey = isCurrentlyEnabled ? "disabledMessage" : "enabledMessage";
            player.sendMessage(getMessage(messageKey));
            return true;
        }
        return false;
    }

    private void setupPreferencesFile() {
        preferencesFile = new File(getDataFolder(), "preferences.json");
        preferencesStore = new PreferencesFichier(preferencesFile, getLogger()::severe);
        if (!preferencesFile.exists()) {
            try {
                getDataFolder().mkdirs();
                preferencesFile.createNewFile();
            } catch (IOException e) {
                getLogger().severe("Could not create preferences.json: " + e.getMessage());
            }
        }
    }

    // Lecture synchrone au démarrage (fichier minuscule) : une lecture asynchrone pouvait croiser une première
    // sauvegarde et écraser les préférences déjà enregistrées
    private void loadPlayerPreferences() {
        playerPreferences.putAll(preferencesStore.lire());
    }

    private void savePlayerPreferencesAsync() {
        // Instantané et numéro pris ensemble, ici : les écritures asynchrones peuvent arriver dans le désordre
        Map<UUID, Boolean> prefsToSave = new HashMap<>(this.playerPreferences);
        long version = preferencesStore.nouvelleVersion();
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> preferencesStore.ecrire(prefsToSave, version));
    }

    /** Sections drops-indirects et son-ramassage de config.yml. */
    private void loadDropSettings() {
        indirect = IndirectSettings.load(config.getConfigurationSection("drops-indirects"), getLogger()::warning);
        inventoryFullDelayMillis = Math.max(0L, config.getLong("delai-inventaire-plein", 15)) * 1000L;
        String name = config.getString("son-ramassage.nom", "ENTITY_ITEM_PICKUP");
        boolean silent = name == null || name.isBlank() || name.trim().equalsIgnoreCase("none");
        Sound sound = silent ? null : soundNamed(name);
        if (sound == null && !silent) {
            getLogger().warning("son-ramassage.nom : son inconnu « " + name + " », ENTITY_ITEM_PICKUP à la place.");
            sound = Sound.ENTITY_ITEM_PICKUP;
        }
        pickupSound = new PickupSound(sound,
            (float) config.getDouble("son-ramassage.volume", 0.2),
            (float) config.getDouble("son-ramassage.hauteur", 1.5));
    }

    /** Ancien nom (ENTITY_ITEM_PICKUP) ou clé (minecraft:entity.item.pickup), null si inconnu. */
    private static Sound soundNamed(String raw) {
        return NomsJeu.son(raw, null, null);
    }

    IndirectSettings indirect() {
        return indirect;
    }

    boolean isBlacklisted(Material material) {
        return blacklist.contains(material);
    }

    void playPickupSound(Player player) {
        PickupSound s = pickupSound;
        if (s.sound() != null) {
            player.playSound(player.getLocation(), s.sound(), s.volume(), s.pitch());
        }
    }

    /**
     * Range la pile dans l'inventaire du joueur (fil principal seulement). Rend ce qui n'y entre pas, ou null si tout
     * y est entré.
     */
    @Nullable ItemStack give(Player player, ItemStack stack) {
        int amount = stack.getAmount();
        ItemStack rest = store(player.getInventory(), stack);
        if (rest == null || rest.getAmount() < amount) playPickupSound(player);
        return rest;
    }

    /**
     * Range la pile dans l'inventaire (fil principal seulement), sans son. Rend ce qui n'y entre pas, lu dans la
     * réponse de {@code addItem} et non dans la pile passée, ou null si tout y est entré.
     */
    private @Nullable ItemStack store(PlayerInventory inventory, ItemStack stack) {
        Map<Integer, ItemStack> left = inventory.addItem(stack);
        return left.isEmpty() ? null : left.values().iterator().next();
    }

    /** Vrai sur le fil principal du serveur, jamais sur le fil d'un monde ou d'une région. */
    boolean isMainThread() {
        return Thread.currentThread() == mainThread;
    }

    /**
     * Passe la main au fil principal pour le tick suivant (inventaire des joueurs, drops posés au sol). Faux si le
     * plugin s'arrête : l'appelant n'annule rien et laisse les drops au jeu.
     */
    boolean later(Runnable task) {
        return remises.deposer(task);
    }

    /** Comme {@link #give} ; ce qui n'entre pas tombe aux pieds du joueur, comme le reste des drops du bloc. */
    void giveOrDrop(Player player, ItemStack stack) {
        giveOrDrop(player, stack, true);
    }

    private void giveOrDrop(Player player, ItemStack stack, boolean sound) {
        ItemStack rest = sound ? give(player, stack) : store(player.getInventory(), stack);
        if (rest != null) dropAtFeet(player, rest);
    }

    /**
     * Comme {@link #giveOrDrop}, depuis une tâche du fil principal. Joueur parti ou passé dans un autre monde : tout
     * tombe à {@code spot}, là où le drop est apparu.
     */
    void giveLater(UUID playerId, ItemStack stack, Location spot) {
        giveLater(playerId, stack, spot, true);
    }

    /** {@code sound} faux pour le butin des mobs, qui n'a jamais joué le son de ramassage. */
    void giveLater(UUID playerId, ItemStack stack, Location spot, boolean sound) {
        Player player = Bukkit.getPlayer(playerId);
        if (player != null && player.isOnline() && player.getWorld().equals(spot.getWorld())) {
            giveOrDrop(player, stack, sound);
        } else if (spot.getWorld() != null) {
            spot.getWorld().dropItem(spot, stack);
        }
    }

    /**
     * Fil principal : amène aux pieds du joueur un objet resté au sol, sans toucher à sa pile, pour que le ramassage
     * normal le prenne en entier. Joueur parti ou passé dans un autre monde, objet déjà ramassé ou fusionné avec un
     * autre : il reste là où il est.
     */
    void bringToFeet(UUID playerId, Item item) {
        Player player = Bukkit.getPlayer(playerId);
        if (player == null || !player.isOnline() || !item.isValid() || !player.getWorld().equals(item.getWorld())) return;
        item.setVelocity(new org.bukkit.util.Vector());
        item.teleport(player.getLocation());
    }

    /**
     * Pose aux pieds du joueur ce que son inventaire n'a pas pu prendre. Là, un autre plugin peut encore le ranger
     * dès son apparition (pages d'inventaire...) : le joueur n'est prévenu que si quelque chose reste vraiment au sol.
     */
    void dropAtFeet(Player player, ItemStack rest) {
        if (rest == null || rest.isEmpty()) return;
        Item dropped;
        droppingRest.set(Boolean.TRUE);
        try {
            dropped = player.getWorld().dropItem(player.getLocation(), rest);
        } finally {
            droppingRest.set(Boolean.FALSE);
        }
        // Apparition annulée (objet rangé ailleurs en entier) : l'entité n'est jamais entrée dans le monde
        if (dropped.isValid()) sendInventoryFullMessage(player);
    }

    /** Vrai pendant {@link #dropAtFeet} sur ce fil. */
    boolean isDroppingRest() {
        return droppingRest.get();
    }

    /** Matériaux de « blacklist » ; un nom inconnu (faute, objet renommé par le jeu) est signalé et ignoré. */
    private Set<Material> loadBlacklist() {
        return config.getStringList("blacklist").stream()
            .map(name -> NomsJeu.materiau(name, getLogger(), "config.yml, blacklist"))
            .filter(Objects::nonNull)
            .collect(Collectors.toUnmodifiableSet());
    }

    public void setPlayerPreference(UUID playerUUID, boolean enable) {
        if (network != null) {
            network.set(playerUUID, enable);
            return;
        }
        if (enable) {
            // Activer signifie retirer la préférence "false" (le défaut est true)
            playerPreferences.remove(playerUUID);
        } else {
            // Désactiver signifie mettre la préférence à "false"
            playerPreferences.put(playerUUID, false);
        }
        savePlayerPreferencesAsync();
    }

    private void sendInventoryFullMessage(Player player) {
        long now = System.currentTimeMillis();
        long lastSent = lastInventoryFullMessage.getOrDefault(player.getUniqueId(), 0L);
        if (now - lastSent >= inventoryFullDelayMillis) {
            lastInventoryFullMessage.put(player.getUniqueId(), now);
            player.sendMessage(getMessage("inventoryFullMessage"));
        }
    }

    // Getters for the API
    protected Set<Material> getBlacklist() {
        return blacklist;
    }

    protected Set<String> getWorldBlacklist() {
        return worldBlacklist;
    }

    protected Map<UUID, Boolean> getPlayerPreferences() {
        return playerPreferences;
    }
}
