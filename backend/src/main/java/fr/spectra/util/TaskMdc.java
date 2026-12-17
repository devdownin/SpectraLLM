package fr.spectra.util;

import org.slf4j.MDC;

/**
 * Liaison MDC d'un identifiant de corrélation ({@code taskKind}, {@code taskId}) pour
 * désentrelacer les journaux des tâches asynchrones concurrentes (ingestion, dataset, DPO,
 * fine-tuning, connecteurs, Désherber).
 *
 * <p>Toujours utiliser dans un bloc {@code try-with-resources} afin de garantir la restauration
 * (ou le nettoyage) du contexte MDC même en cas d'exception.</p>
 */
public final class TaskMdc {

    public static final String KEY_TASK_KIND = "taskKind";
    public static final String KEY_TASK_ID = "taskId";

    private TaskMdc() {}

    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    public static Scope bind(String kind, String taskId) {
        String prevKind = MDC.get(KEY_TASK_KIND);
        String prevId = MDC.get(KEY_TASK_ID);
        if (kind != null && !kind.isBlank()) {
            MDC.put(KEY_TASK_KIND, kind);
        } else {
            MDC.remove(KEY_TASK_KIND);
        }
        if (taskId != null && !taskId.isBlank()) {
            MDC.put(KEY_TASK_ID, taskId);
        } else {
            MDC.remove(KEY_TASK_ID);
        }
        return () -> {
            restore(KEY_TASK_KIND, prevKind);
            restore(KEY_TASK_ID, prevId);
        };
    }

    public static Runnable wrap(String kind, String taskId, Runnable task) {
        return () -> {
            try (Scope ignored = bind(kind, taskId)) {
                task.run();
            }
        };
    }

    private static void restore(String key, String previousValue) {
        if (previousValue == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previousValue);
        }
    }
}
