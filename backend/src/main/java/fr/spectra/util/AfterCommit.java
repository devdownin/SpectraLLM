package fr.spectra.util;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Effets de bord qui ne doivent voir (ou publier) que des données validées en base. */
public final class AfterCommit {

    private AfterCommit() {}

    public static boolean inTransaction() {
        return TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive();
    }

    /** Exécute {@code action} après le commit, jamais après un rollback ; aussitôt hors transaction. */
    public static void run(Runnable action) {
        if (!inTransaction()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
