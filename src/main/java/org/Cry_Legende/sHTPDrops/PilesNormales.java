package org.Cry_Legende.sHTPDrops;

/** Découpe une quantité en piles que le jeu sait enregistrer. Sans lien avec le serveur, pour être essayé seul. */
final class PilesNormales {

    private PilesNormales() {
    }

    /** Les quantités des piles : pleines, puis le reste. Vide pour une quantité nulle ou négative. */
    static int[] decouper(int quantite, int taille) {
        int pleine = Math.max(1, taille);
        int[] piles = new int[Math.max(0, Math.ceilDiv(quantite, pleine))];
        for (int i = 0; i < piles.length; i++) {
            piles[i] = Math.min(pleine, quantite - i * pleine);
        }
        return piles;
    }
}
