package org.Cry_Legende.sHTPDrops;

import com.destroystokyo.paper.event.block.BlockDestroyEvent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.block.ShulkerBox;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.BoundingBox;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Drops qui ne passent pas par BlockDropItemEvent mais viennent quand même d'un geste du joueur qui a le ramassage
 * actif : objets qu'un autre plugin fait apparaître pendant qu'il traite la casse d'un bloc ou le coup porté à une
 * entité qui sert de bloc, et blocs qui tombent juste après faute de support (canne à sucre, cactus, bambou...).
 *
 * <p>Chaque geste ouvre une fenêtre sur le fil qui le traite ; un objet qui apparaît sur ce fil pendant qu'elle est
 * ouverte, près de son centre, va au joueur. Casse : de LOWEST jusqu'à la fin de BlockDropItemEvent, ou de
 * BlockBreakEvent quand le bloc ne lâche rien lui-même. Coup : le temps de l'événement. Bloc tombé : tant que le bloc
 * est encore en place, c'est-à-dire pendant que le jeu lâche son butin. Une fenêtre ne vaut que pour le tick en
 * cours.</p>
 *
 * <p>Une casse annoncée par un autre plugin (enchant de zone) n'a pas de BlockDropItemEvent : sa fenêtre se ferme avec la casse
 * pendant laquelle elle a été annoncée, et au plus tard au geste suivant d'un autre joueur ou à une mort. Sans cela, ce que
 * d'autres lâchent à côté dans le même tick irait à celui qui casse.</p>
 */
final class IndirectDropsListener implements Listener {

    private static final BlockFace[] VERTICAL = {BlockFace.UP, BlockFace.DOWN};
    /** Ticks pendant lesquels un bloc voisin reste suivi : le jeu le fait tomber au tick suivant. */
    private static final int FOLLOW_TICKS = 3;
    /** Délai de ramassage d'un objet que personne ne doit ramasser (décor, objet d'animation). */
    private static final int NEVER_PICKUP = Short.MAX_VALUE;
    /** Ajouts entre deux nettoyages des blocs suivis expirés. */
    private static final int SWEEP_EVERY = 64;

    private enum Kind {BREAK, HIT, FALL}

    private record Window(Kind kind, Object source, UUID player, Block block, World world,
                          double x, double y, double z, Material material, Follow follow) {
    }

    /** Fenêtres ouvertes sur un fil pendant le tick en cours. */
    private static final class Windows {
        final ArrayList<Window> open = new ArrayList<>(4);
        int tick = Integer.MIN_VALUE;

        Window find(Object source) {
            for (Window window : open) {
                if (window.source() == source) return window;
            }
            return null;
        }

        /** Ferme cette fenêtre et celles ouvertes après elle, pendant qu'elle était traitée. */
        void close(Window window) {
            open.subList(open.indexOf(window), open.size()).clear();
        }

        /** Garde cette fenêtre et ferme celles ouvertes après elle. */
        void closeNested(Window window) {
            open.subList(open.indexOf(window) + 1, open.size()).clear();
        }
    }

    private record Spot(UUID world, int x, int y, int z) {
        static Spot of(Block block) {
            return new Spot(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
        }
    }

    /** Bloc voisin d'un bloc cassé, suivi jusqu'au tick {@code until} : s'il tombe, son butin va à {@code player}. */
    private record Follow(UUID player, BlockFace direction, int until, int depth) {
    }

    private final SHTPDrops plugin;
    private final Thread mainThread;
    private final ThreadLocal<Windows> windows = ThreadLocal.withInitial(Windows::new);
    // Rempli sur le fil principal (casse), lu et prolongé sur les fils des mondes (bloc qui tombe)
    private final ConcurrentHashMap<Spot, Follow> follows = new ConcurrentHashMap<>();
    private final AtomicInteger addsSinceSweep = new AtomicInteger();

    IndirectDropsListener(SHTPDrops plugin, Thread mainThread) {
        this.plugin = plugin;
        this.mainThread = mainThread;
    }

    private Windows forThisTick() {
        Windows w = windows.get();
        int now = Bukkit.getCurrentTick();
        if (w.tick != now) {
            w.open.clear();
            w.tick = now;
        }
        return w;
    }

    /** Fenêtres du tick en cours sur ce fil, ou null s'il n'y en a pas. */
    private Windows openThisTick() {
        Windows w = windows.get();
        return w.tick == Bukkit.getCurrentTick() && !w.open.isEmpty() ? w : null;
    }

    // ------------------------------------------------------------------ casse d'un bloc

    /**
     * Ferme les casses en attente de butin, sauf celles de ce joueur (null : toutes). Celles qui sont ouvertes sont toujours du
     * même joueur, chaque casse fermant ici celles des autres : la première suffit à le savoir, même avec cinquante blocs cassés.
     */
    private void closeBreaks(@Nullable UUID except) {
        Windows w = openThisTick();
        if (w == null) return;
        for (Window window : w.open) {
            if (window.kind() != Kind.BREAK) continue;
            if (!window.player().equals(except)) w.open.removeIf(other -> other.kind() == Kind.BREAK);
            return;
        }
    }

    /** Un joueur meurt, ou en tue un autre être vivant : ce qui tombe alors n'est pas le butin d'une casse déjà finie. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onDeath(EntityDeathEvent event) {
        Player killer = event.getEntity().getKiller();
        if (event.getEntity() instanceof Player) {
            closeBreaks(null);
        } else if (killer != null) {
            closeBreaks(killer.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBreakStart(BlockBreakEvent event) {
        closeBreaks(event.getPlayer().getUniqueId());
        IndirectSettings settings = plugin.indirect();
        if (!settings.pluginDrops() && !settings.unsupported()) return;
        Player player = event.getPlayer();
        Block block = event.getBlock();
        Material type = block.getType();
        if (plugin.shouldCancelEvent(player, type)) return;
        forThisTick().open.add(new Window(Kind.BREAK, event, player.getUniqueId(), block, block.getWorld(),
            block.getX() + 0.5, block.getY() + 0.5, block.getZ() + 0.5, type, null));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBreakEnd(BlockBreakEvent event) {
        Windows w = openThisTick();
        Window window = w == null ? null : w.find(event);
        if (window == null) return;
        if (event.isCancelled()) {
            w.close(window);
            return;
        }
        if (plugin.indirect().unsupported()) {
            follow(event.getBlock(), window.player(), null, 0);
        }
        // Le jeu lâche le butin du bloc juste après (BlockDropItemEvent) : sa fenêtre reste ouverte jusque-là, seule
        if (event.isDropItems()) {
            w.closeNested(window);
        } else {
            w.close(window);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBreakDropsEnd(BlockDropItemEvent event) {
        Windows w = openThisTick();
        if (w == null) return;
        Block block = event.getBlock();
        for (Window window : w.open) {
            if (window.kind() == Kind.BREAK && window.block().equals(block)) {
                w.close(window);
                return;
            }
        }
    }

    /**
     * Objet que le plugin qui le fait apparaître marque comme portant une autre quantité que sa pile (ramassage par
     * les créatures coupé, nom affiché) : même règle que les pages d'inventaire pour un objet qu'elles ne rangent pas.
     */
    private static boolean hidesItsAmount(Item item) {
        return !item.canMobPickup() || item.customName() != null;
    }

    private static boolean isContainer(Block block) {
        BlockState state = block.getState(false);
        return state instanceof Container && !(state instanceof ShulkerBox);
    }

    // ------------------------------------------------------------------ coup porté à une entité qui sert de bloc

    @EventHandler(priority = EventPriority.LOWEST)
    public void onHitStart(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player player)) return;
        IndirectSettings settings = plugin.indirect();
        Entity entity = event.getEntity();
        if (!settings.pluginDrops() || !settings.blockEntities().contains(entity.getType())) return;
        if (plugin.shouldCancelEvent(player, null)) return;
        BoundingBox box = entity.getBoundingBox();
        forThisTick().open.add(new Window(Kind.HIT, event, player.getUniqueId(), null, entity.getWorld(),
            box.getCenterX(), box.getCenterY(), box.getCenterZ(), null, null));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onHitEnd(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player)) return;
        Windows w = openThisTick();
        if (w != null) w.open.removeIf(window -> window.source() == event);
    }

    // ------------------------------------------------------------------ bloc qui tombe faute de support

    /** Suit les voisins de {@code from} (au-dessus et en dessous, ou dans le sens de la chute) qui peuvent tomber. */
    private void follow(Block from, UUID player, BlockFace direction, int depth) {
        if (depth >= plugin.indirect().unsupportedMax()) return;
        int until = Bukkit.getCurrentTick() + FOLLOW_TICKS;
        for (BlockFace face : direction == null ? VERTICAL : new BlockFace[]{direction}) {
            Block next = from.getRelative(face);
            Material type = next.getType();
            // Un bloc plein (pierre, terre, sable...) ne tombe jamais en objet faute de support
            if (type.isAir() || type.isOccluding()) continue;
            follows.put(Spot.of(next), new Follow(player, face, until, depth + 1));
            if (addsSinceSweep.incrementAndGet() >= SWEEP_EVERY) {
                addsSinceSweep.set(0);
                int now = Bukkit.getCurrentTick();
                follows.values().removeIf(f -> f.until() < now);
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onFallStart(BlockDestroyEvent event) {
        // Cas courant (personne n'a cassé de bloc ces derniers ticks) écarté sans rien calculer
        if (follows.isEmpty()) return;
        Block block = event.getBlock();
        Follow follow = follows.remove(Spot.of(block));
        if (follow == null || follow.until() < Bukkit.getCurrentTick()) return;
        Player player = Bukkit.getPlayer(follow.player());
        Material type = block.getType();
        if (player == null || plugin.shouldCancelEvent(player, type)) return;
        forThisTick().open.add(new Window(Kind.FALL, event, follow.player(), block, block.getWorld(),
            block.getX() + 0.5, block.getY() + 0.5, block.getZ() + 0.5, type, follow));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onFallEnd(BlockDestroyEvent event) {
        Windows w = openThisTick();
        Window window = w == null ? null : w.find(event);
        if (window == null) return;
        if (event.isCancelled()) {
            w.open.remove(window);
            return;
        }
        // Le jeu lâche le butin juste après cet événement, bloc encore en place : la fenêtre se ferme quand il n'y est plus
        follow(event.getBlock(), window.player(), window.follow().direction(), window.follow().depth());
    }

    // ------------------------------------------------------------------ objet qui apparaît

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onItemSpawn(ItemSpawnEvent event) {
        Windows w = openThisTick();
        // Drop que ce plugin pose lui-même au sol : déjà traité
        if (w == null || plugin.isDroppingRest()) return;
        Item item = event.getEntity();
        Location at = item.getLocation();
        IndirectSettings settings = plugin.indirect();
        double best = settings.radius() * settings.radius();
        Window target = null;
        for (Iterator<Window> it = w.open.iterator(); it.hasNext(); ) {
            Window window = it.next();
            if (window.kind() == Kind.FALL) {
                // Bloc déjà remplacé : son butin est passé
                if (window.block().getType() != window.material()) {
                    it.remove();
                    continue;
                }
            } else if (!settings.pluginDrops()) {
                continue;
            }
            if (window.world() != at.getWorld()) continue;
            double dx = at.getX() - window.x(), dy = at.getY() - window.y(), dz = at.getZ() - window.z();
            double distance = dx * dx + dy * dy + dz * dz;
            if (distance <= best) {
                best = distance;
                target = window;
            }
        }
        if (target == null) return;
        // Un objet qu'un joueur vient de jeter à côté du bloc est à lui, pas à celui qui casse
        if (item.getPickupDelay() >= NEVER_PICKUP || !item.canPlayerPickup() || item.getThrower() != null) return;
        // Le contenu d'un conteneur cassé tombe au sol (voir SHTPDrops#onBlockBreak) ; lu ici, pas à chaque casse
        if (target.kind() == Kind.BREAK && isContainer(target.block())) return;
        UUID owner = item.getOwner();
        if (owner != null && !owner.equals(target.player())) return;
        ItemStack stack = item.getItemStack();
        if (stack.isEmpty() || plugin.isBlacklisted(stack.getType())) return;
        Player player = Bukkit.getPlayer(target.player());
        if (player == null || plugin.shouldCancelEvent(player, target.material())) return;

        // Quantité cachée : un empileur fait apparaître une pile visible et garde le vrai nombre de son côté (spawners
        // ou tonneau cassés, jusqu'à des milliers d'objets dans une seule entité). Donner la pile visible et retirer
        // l'entité perdait tout le reste : l'objet n'est ni retiré ni redonné, il est amené aux pieds du joueur au
        // tick suivant et le ramassage normal (empileur, pages d'inventaire) le prend en entier.
        if (hidesItsAmount(item)) {
            UUID playerId = target.player();
            plugin.later(() -> plugin.bringToFeet(playerId, item));
            return;
        }

        if (Thread.currentThread() == mainThread) {
            // Ce qui n'entre pas tombe aux pieds du joueur, comme le reste des drops du bloc
            event.setCancelled(true);
            plugin.giveOrDrop(player, stack.clone());
        } else {
            // Fil d'un monde : l'inventaire du joueur ne se touche que sur le fil principal, au tick suivant
            UUID playerId = target.player();
            ItemStack copy = stack.clone();
            Location spot = at.clone();
            if (plugin.later(() -> plugin.giveLater(playerId, copy, spot))) {
                event.setCancelled(true);
            }
        }
    }
}
