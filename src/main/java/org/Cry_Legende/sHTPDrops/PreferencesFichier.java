package org.Cry_Legende.sHTPDrops;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * preferences.json : les joueurs qui ont coupé la téléportation des drops. Chaque sauvegarde porte un
 * numéro, pris au moment où elle est demandée : une écriture asynchrone en retard ne remet jamais en place une
 * préférence plus ancienne que celle déjà écrite.
 */
final class PreferencesFichier {

    private static final Type TYPE = new TypeToken<Map<UUID, Boolean>>() {
    }.getType();

    private final File file;
    private final Consumer<String> warn;
    private final Gson gson = new Gson();
    private long demandee;
    private long ecrite;

    PreferencesFichier(File file, Consumer<String> warn) {
        this.file = file;
        this.warn = warn;
    }

    /** Lecture au démarrage (fichier minuscule). Un fichier illisible est gardé en .corrupt et rend une liste vide. */
    Map<UUID, Boolean> lire() {
        if (!file.exists() || file.length() == 0) return new HashMap<>();
        try (Reader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            Map<UUID, Boolean> loaded = gson.fromJson(reader, TYPE);
            return loaded == null ? new HashMap<>() : new HashMap<>(loaded);
        } catch (IOException | JsonParseException e) {
            warn.accept("preferences.json illisible, une copie est gardée dans preferences.json.corrupt : " + e.getMessage());
            // La prochaine sauvegarde réécrira le fichier : on garde une copie du fichier illisible
            try {
                Files.copy(file.toPath(), new File(file.getParentFile(), "preferences.json.corrupt").toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
                // pas de copie, tant pis
            }
            return new HashMap<>();
        }
    }

    /** Numéro de la prochaine sauvegarde : à prendre en même temps que l'instantané des préférences. */
    synchronized long nouvelleVersion() {
        return ++demandee;
    }

    /** Écrit l'instantané, sauf si une sauvegarde plus récente est déjà passée. Fichier temporaire puis remplacement. */
    synchronized void ecrire(Map<UUID, Boolean> instantane, long version) {
        if (version < ecrite) return;
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (Writer writer = Files.newBufferedWriter(tmp.toPath(), StandardCharsets.UTF_8)) {
            gson.toJson(instantane, TYPE, writer);
        } catch (IOException e) {
            warn.accept("preferences.json non enregistré : " + e.getMessage());
            return;
        }
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            ecrite = version;
        } catch (IOException e) {
            warn.accept("preferences.json non remplacé : " + e.getMessage());
        }
    }
}
