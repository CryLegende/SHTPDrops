package org.Cry_Legende.sHTPDrops;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Drops pris sur le fil d'une région et remis au joueur sur le fil principal. Les fils des régions déposent ici, une
 * seule tâche par tick vide la file, et l'arrêt du plugin la vide aussi : les drops pris au dernier tick avant un
 * arrêt arrivent quand même (les joueurs sont encore connectés quand les plugins s'arrêtent).
 */
final class RemisesDifferees {

    private final ConcurrentLinkedQueue<Runnable> file = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean planifiee = new AtomicBoolean();
    private final BooleanSupplier actif;
    private final Consumer<Runnable> planificateur;
    private final Consumer<RuntimeException> erreur;

    /**
     * @param actif         vrai tant que le plugin peut planifier une tâche
     * @param planificateur lance la tâche donnée au prochain tick, sur le fil principal
     * @param erreur        reçoit l'erreur d'une remise, sans arrêter les suivantes
     */
    RemisesDifferees(BooleanSupplier actif, Consumer<Runnable> planificateur, Consumer<RuntimeException> erreur) {
        this.actif = actif;
        this.planificateur = planificateur;
        this.erreur = erreur;
    }

    /**
     * Dépose une remise pour le fil principal. Faux si elle n'a pas pu l'être (plugin en cours d'arrêt) : l'appelant
     * laisse alors l'événement au jeu, rien n'est retiré.
     */
    boolean deposer(Runnable remise) {
        if (!actif.getAsBoolean()) {
            return false;
        }
        file.add(remise);
        if (planifiee.compareAndSet(false, true)) {
            try {
                planificateur.accept(this::vider);
            } catch (RuntimeException refus) {
                planifiee.set(false);
                // Retirée ici : l'appelant garde ses drops. Déjà prise par un vidage : elle est donnée.
                return !file.remove(remise);
            }
        }
        return true;
    }

    /** Fil principal : donne tout ce qui attend, dans l'ordre de dépôt. */
    void vider() {
        planifiee.set(false);
        Runnable remise;
        while ((remise = file.poll()) != null) {
            try {
                remise.run();
            } catch (RuntimeException e) {
                erreur.accept(e);
            }
        }
    }
}
