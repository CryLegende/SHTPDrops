package org.Cry_Legende.sHTPDrops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

class RemisesDiffereesTest {

    private final List<Runnable> planifiees = new ArrayList<>();
    private final List<RuntimeException> erreurs = new ArrayList<>();
    private final AtomicBoolean actif = new AtomicBoolean(true);

    private RemisesDifferees remises(Consumer<Runnable> planificateur) {
        return new RemisesDifferees(actif::get, planificateur, erreurs::add);
    }

    private RemisesDifferees remises() {
        return remises(planifiees::add);
    }

    @Test
    void uneSeuleTacheParTickPourToutesLesRemises() {
        RemisesDifferees remises = remises();
        List<String> donnees = new ArrayList<>();
        assertTrue(remises.deposer(() -> donnees.add("a")));
        assertTrue(remises.deposer(() -> donnees.add("b")));
        assertTrue(remises.deposer(() -> donnees.add("c")));
        assertEquals(1, planifiees.size());

        planifiees.get(0).run();
        assertEquals(List.of("a", "b", "c"), donnees);

        // Tick suivant : une nouvelle remise replanifie une tâche, les anciennes ne repassent pas
        assertTrue(remises.deposer(() -> donnees.add("d")));
        assertEquals(2, planifiees.size());
        planifiees.get(1).run();
        assertEquals(List.of("a", "b", "c", "d"), donnees);
    }

    @Test
    void arretDuPluginAvantLeTickSuivantRienNEstPerdu() {
        // Le serveur s'arrête après le tick où les drops ont été pris : la tâche planifiée ne tourne jamais
        RemisesDifferees remises = remises();
        List<String> donnees = new ArrayList<>();
        remises.deposer(() -> donnees.add("pioche"));
        remises.deposer(() -> donnees.add("zombie"));

        actif.set(false);
        remises.vider();
        assertEquals(List.of("pioche", "zombie"), donnees);

        // La tâche planifiée qui tournerait quand même ne redonne rien
        planifiees.get(0).run();
        assertEquals(List.of("pioche", "zombie"), donnees);
    }

    @Test
    void pluginArreteLaRemiseEstRefuseeEtLeJeuGardeLesDrops() {
        actif.set(false);
        RemisesDifferees remises = remises();
        AtomicBoolean donnee = new AtomicBoolean();
        assertFalse(remises.deposer(() -> donnee.set(true)));
        assertTrue(planifiees.isEmpty());
        remises.vider();
        assertFalse(donnee.get());
    }

    @Test
    void planificateurRefuseLaRemiseEstRetiree() {
        RemisesDifferees remises = remises(tache -> {
            throw new IllegalStateException("Plugin attempted to register task while disabled");
        });
        AtomicBoolean donnee = new AtomicBoolean();
        assertFalse(remises.deposer(() -> donnee.set(true)));
        remises.vider();
        assertFalse(donnee.get());

        // Le planificateur refusé ne bloque pas les remises suivantes
        RemisesDifferees suivantes = remises();
        assertTrue(suivantes.deposer(() -> donnee.set(true)));
        assertEquals(1, planifiees.size());
    }

    @Test
    void uneRemiseEnErreurNEmpechePasLesAutres() {
        RemisesDifferees remises = remises();
        List<String> donnees = new ArrayList<>();
        remises.deposer(() -> donnees.add("avant"));
        remises.deposer(() -> {
            throw new IllegalArgumentException("monde déchargé");
        });
        remises.deposer(() -> donnees.add("après"));
        planifiees.get(0).run();
        assertEquals(List.of("avant", "après"), donnees);
        assertEquals(1, erreurs.size());
    }

    @Test
    void remiseDeposeePendantLeVidageEstDonnee() {
        RemisesDifferees remises = remises();
        List<String> donnees = new ArrayList<>();
        remises.deposer(() -> {
            donnees.add("premiere");
            // Un objet posé au sol pendant la remise peut en déposer une autre (drop indirect)
            remises.deposer(() -> donnees.add("seconde"));
        });
        planifiees.get(0).run();
        // Déposée pendant le vidage : prise dans le même passage ou par la tâche replanifiée, jamais perdue
        planifiees.subList(1, planifiees.size()).forEach(Runnable::run);
        assertEquals(List.of("premiere", "seconde"), donnees);
    }
}
