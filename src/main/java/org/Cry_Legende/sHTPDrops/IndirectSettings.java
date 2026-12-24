package org.Cry_Legende.sHTPDrops;

import org.Cry_Legende.socle.NomsJeu;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.EntityType;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import java.util.function.Consumer;

/** Section drops-indirects de config.yml, relue d'un bloc par /shtpdrops reload. */
record IndirectSettings(boolean pluginDrops, Set<EntityType> blockEntities, boolean unsupported, int unsupportedMax,
                        double radius) {

    static IndirectSettings load(ConfigurationSection section, Consumer<String> warn) {
        if (section == null) {
            return new IndirectSettings(true, EnumSet.of(EntityType.INTERACTION, EntityType.SHULKER), true, 64, 3.0);
        }
        Set<EntityType> entities = EnumSet.noneOf(EntityType.class);
        for (String name : section.getStringList("entites-bloc")) {
            // Identifiant du jeu (minecraft:interaction) ou ancien nom (INTERACTION) ; inconnu = signalé et ignoré
            EntityType type = NomsJeu.entite(name, null, null);
            if (type != null) {
                entities.add(type);
            } else {
                warn.accept("drops-indirects.entites-bloc : entité inconnue « " + name + " », ignorée.");
            }
        }
        return new IndirectSettings(
            section.getBoolean("objets-des-plugins", true),
            Collections.unmodifiableSet(entities),
            section.getBoolean("blocs-sans-support", true),
            Math.max(1, section.getInt("blocs-sans-support-max", 64)),
            Math.max(0.5, section.getDouble("rayon", 3.0)));
    }
}
