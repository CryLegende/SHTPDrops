package org.Cry_Legende.sHTPDrops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PreferencesFichierTest {

    @TempDir
    Path dossier;

    private final List<String> avertissements = new ArrayList<>();

    private PreferencesFichier fichier() {
        return new PreferencesFichier(dossier.resolve("preferences.json").toFile(), avertissements::add);
    }

    @Test
    void ecritureEtRelecture() {
        PreferencesFichier fichier = fichier();
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        Map<UUID, Boolean> instantane = new HashMap<>();
        instantane.put(a, false);
        instantane.put(b, false);
        fichier.ecrire(instantane, fichier.nouvelleVersion());

        Map<UUID, Boolean> relu = fichier().lire();
        assertEquals(instantane, relu);
        assertFalse(Files.exists(dossier.resolve("preferences.json.tmp")), "le fichier temporaire est remplacé, pas laissé");
        assertTrue(avertissements.isEmpty());
    }

    @Test
    void uneEcritureEnRetardNeRemetPasUneAnciennePreference() {
        PreferencesFichier fichier = fichier();
        UUID joueur = UUID.randomUUID();
        // Le joueur coupe puis rétablit : deux instantanés, numérotés dans l'ordre des demandes
        Map<UUID, Boolean> coupe = new HashMap<>(Map.of(joueur, false));
        long v1 = fichier.nouvelleVersion();
        Map<UUID, Boolean> retabli = new HashMap<>();
        long v2 = fichier.nouvelleVersion();

        // Les tâches asynchrones passent dans l'ordre inverse
        fichier.ecrire(retabli, v2);
        fichier.ecrire(coupe, v1);

        assertEquals(retabli, fichier().lire(), "la préférence la plus récente reste");
    }

    @Test
    void uneEcritureRecentePasseApresUneAncienne() {
        PreferencesFichier fichier = fichier();
        UUID joueur = UUID.randomUUID();
        long v1 = fichier.nouvelleVersion();
        fichier.ecrire(new HashMap<>(), v1);
        long v2 = fichier.nouvelleVersion();
        fichier.ecrire(new HashMap<>(Map.of(joueur, false)), v2);
        assertEquals(Map.of(joueur, false), fichier().lire());
    }

    @Test
    void fichierAbsentOuVideDonneUneListeVide() throws Exception {
        assertTrue(fichier().lire().isEmpty());
        Files.writeString(dossier.resolve("preferences.json"), "", StandardCharsets.UTF_8);
        assertTrue(fichier().lire().isEmpty());
        assertTrue(avertissements.isEmpty());
    }

    @Test
    void fichierIllisibleEstGardeEnCorrupt() throws Exception {
        Files.writeString(dossier.resolve("preferences.json"), "{pas du json", StandardCharsets.UTF_8);
        assertTrue(fichier().lire().isEmpty());
        assertEquals(1, avertissements.size());
        File copie = dossier.resolve("preferences.json.corrupt").toFile();
        assertTrue(copie.exists());
        assertEquals("{pas du json", Files.readString(copie.toPath(), StandardCharsets.UTF_8));
    }
}
