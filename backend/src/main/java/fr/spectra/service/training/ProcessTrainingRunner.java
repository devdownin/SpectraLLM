package fr.spectra.service.training;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Exécute l'entraînement <b>sur l'hôte</b>, par {@code ProcessBuilder}.
 *
 * <p>Mode historique, conservé pour le développement local et l'exécution hors conteneur. Il
 * suppose la présence de {@code scripts/train.sh}, de {@code scripts/export_gguf.py} et d'un
 * interpréteur Python — trois choses absentes de l'image {@code spectra-api}, d'où
 * {@link #isAvailable()}.
 *
 * <p><b>La disponibilité est mesurée, pas supposée.</b> C'est tout l'objet de F1 : auparavant le
 * service tentait l'exécution et découvrait l'absence en cours de route, après avoir accepté le
 * job et produit un jeu de données. Ici, l'absence est constatée avant l'acceptation et
 * remontée telle quelle à l'exploitant.
 *
 * <p>Mode <b>par défaut</b> ({@code spectra.fine-tuning.runner=process}). Pour exécuter
 * l'entraînement en conteneur, voir {@link HttpTrainingRunner} et le profil compose
 * {@code trainer}. Les deux s'excluent : {@code matchIfMissing} garantit qu'une configuration
 * existante, qui ne connaît pas cette clé, garde le comportement qu'elle avait.
 */
@Component
@ConditionalOnProperty(prefix = "spectra.fine-tuning", name = "runner",
        havingValue = "process", matchIfMissing = true)
public class ProcessTrainingRunner implements TrainingRunner {

    private static final Logger log = LoggerFactory.getLogger(ProcessTrainingRunner.class);

    private final Path workDir;
    private final String trainingScript;
    private final String exportScript;
    private final String pythonBin;

    /** Processus vivants, par job — c'est ce qui rend l'annulation effective. */
    private final Map<String, Process> activeProcesses = new ConcurrentHashMap<>();
    private final Set<Process> cancelledProcesses = ConcurrentHashMap.newKeySet();

    public ProcessTrainingRunner(
            @Value("${spectra.fine-tuning.work-dir:./data/fine-tuning}") String workDir,
            @Value("${spectra.fine-tuning.script:./scripts/train.sh}") String trainingScript,
            @Value("${spectra.fine-tuning.export-script:./scripts/export_gguf.py}") String exportScript,
            @Value("${spectra.fine-tuning.python:python3}") String pythonBin) {
        this.workDir = Path.of(workDir);
        // Chemin absolu : le processus s'exécute avec workDir comme répertoire courant, un
        // chemin relatif y serait résolu depuis le mauvais endroit.
        this.trainingScript = Path.of(trainingScript).toAbsolutePath().toString();
        this.exportScript = Path.of(exportScript).toAbsolutePath().toString();
        this.pythonBin = pythonBin;
    }

    @Override
    public boolean isAvailable() {
        return unavailabilityReason() == null;
    }

    @Override
    public String quantizationUnavailabilityReason(fr.spectra.dto.GgufQuantization quantization) {
        if (quantization == null || quantization == fr.spectra.dto.GgufQuantization.Q8_0) {
            return null;
        }
        String envBin = System.getenv("LLAMA_QUANTIZE_BIN");
        if (envBin != null && !envBin.isBlank()) {
            Path p = Path.of(envBin.trim());
            if (Files.isRegularFile(p) && Files.isExecutable(p)) return null;
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (String dir : pathEnv.split(java.io.File.pathSeparator)) {
                if (dir == null || dir.isBlank()) continue;
                for (String name : List.of("llama-quantize", "llama-quantize.exe")) {
                    try {
                        Path candidate = Path.of(dir, name);
                        if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return null;
                    } catch (Exception ignored) {}
                }
            }
        }
        return "La quantification " + quantization.name()
                + " exige le binaire 'llama-quantize' (introuvable dans PATH ou LLAMA_QUANTIZE_BIN). "
                + "Installez llama.cpp, définissez LLAMA_QUANTIZE_BIN, ou choisissez Q8_0.";
    }

    @Override
    public String unavailabilityReason() {
        if (!Files.isRegularFile(Path.of(trainingScript))) {
            // Le motif nomme le REMÈDE, pas seulement la cause. C'est la seule chose que
            // l'exploitant voit : un « fichier introuvable » le laisse chercher un fichier qui
            // est pourtant bien dans le dépôt — le script n'est pas absent, il est hors de
            // portée de la JVM, et les deux situations n'appellent pas la même action.
            return "script d'entraînement introuvable : " + trainingScript
                    + ". Sous Docker, c'est attendu : l'image spectra-api est une JRE qui ne "
                    + "contient ni scripts/ ni Python. Relancez la pile avec "
                    + "« ./scripts/start.sh --trainer » (scripts\\start.bat --trainer sous "
                    + "Windows) : le service spectra-trainer démarre et l'API lui délègue "
                    + "l'entraînement. Hors conteneur, installez les dépendances "
                    + "(pip install -r scripts/requirements.txt) et lancez l'API depuis la "
                    + "racine du dépôt — un chemin relatif est résolu depuis le répertoire "
                    + "courant du processus. Configurez spectra.fine-tuning.script si le script "
                    + "vit ailleurs.";
        }
        return null;
    }

    @Override
    public int train(TrainingSpec spec, Consumer<String> onLine, BooleanSupplier cancelled)
            throws Exception {
        // Arguments POSITIONNELS : c'est ici, et nulle part ailleurs, que leur ordre compte.
        // Il doit suivre l'en-tête de train.sh — d'où TrainingSpec, qui empêche l'appelant de
        // se tromper de rang sans que rien n'échoue (F10).
        List<String> command = List.of(
                trainingScript,
                spec.datasetFile().toAbsolutePath().toString(),
                spec.adapterPath().toAbsolutePath().toString(),
                spec.baseHfRepo(),
                String.valueOf(spec.loraRank()),
                String.valueOf(spec.loraAlpha()),
                String.valueOf(spec.epochs()),
                String.valueOf(spec.learningRate()),
                String.valueOf(spec.packing()),
                String.valueOf(spec.dpo()),
                String.valueOf(spec.orpo()),
                String.valueOf(spec.valSplit()));
        return run(spec.jobId(), "train", command, onLine, cancelled);
    }

    @Override
    public int exportGguf(ExportSpec spec, Consumer<String> onLine, BooleanSupplier cancelled)
            throws Exception {
        List<String> command = new ArrayList<>(List.of(
                pythonBin, exportScript,
                "--adapter", spec.adapterPath().toAbsolutePath().toString(),
                "--output", spec.outputDir().toAbsolutePath().toString(),
                "--model-name", spec.modelName(),
                "--base-model", spec.baseHfRepo(),
                "--quantization", spec.quantization()));
        return run(spec.jobId(), "export", command, onLine, cancelled);
    }

    @Override
    public boolean cancel(String jobId) {
        Process process = activeProcesses.get(jobId);
        if (process == null) {
            return false;
        }
        synchronized (process) {
            if (activeProcesses.get(jobId) != process) return false;
            cancelledProcesses.add(process);
            stopProcessTree(process);
        }
        return true;
    }

    /**
     * Lance un sous-processus, diffuse sa sortie ligne à ligne et respecte l'annulation.
     *
     * @return le code de sortie du processus
     */
    private int run(String jobId, String label, List<String> command,
                    Consumer<String> onLine, BooleanSupplier cancelled) throws Exception {
        log.info("Job {}: commande = {}", jobId, String.join(" ", command));

        ProcessBuilder pb = new ProcessBuilder(command)
                .directory(workDir.toFile())
                .redirectErrorStream(true);

        if (cancelled.getAsBoolean()) return -1;
        Process process = pb.start();
        activeProcesses.put(jobId, process);

        try {
            // A cancel can arrive between the initial check, start(), and registration.
            if (cancelled.getAsBoolean()) stopProcessTree(process);
            try (BufferedReader reader =
                         new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while (true) {
                    if (cancelled.getAsBoolean() || cancelledProcesses.contains(process)) {
                        stopProcessTree(process);
                        break;
                    }
                    line = reader.readLine();
                    if (line == null) break;
                    log.info("Job {} [{}]: {}", jobId, label, line);
                    if (onLine != null) onLine.accept(line);
                }
            } catch (IOException e) {
                // destroyForcibly can close stdout during a concurrent read.
                if (!cancelled.getAsBoolean() && !cancelledProcesses.contains(process)) throw e;
            }
            return process.waitFor();
        } finally {
            try {
                // Also stop children when a consumer throws or the runner is interrupted.
                stopProcessTree(process);
            } finally {
                synchronized (process) {
                    activeProcesses.remove(jobId, process);
                    cancelledProcesses.remove(process);
                }
            }
        }
    }

    /** Kill descendants while their parent can still reap them, then the parent itself. */
    private void stopProcessTree(Process process) {
        synchronized (process) {
            List<ProcessHandle> descendants = process.descendants().toList();
            // descendants() visits parents before children on common platforms; reverse the
            // snapshot so a converter's own children are stopped before the converter.
            for (int i = descendants.size() - 1; i >= 0; i--) {
                descendants.get(i).destroyForcibly();
            }
            boolean interrupted = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            for (ProcessHandle child : descendants) {
                try {
                    long remaining = deadline - System.nanoTime();
                    if (remaining > 0 && child.isAlive()) {
                        child.onExit().get(remaining, TimeUnit.NANOSECONDS);
                    }
                } catch (InterruptedException e) {
                    interrupted = true;
                    break;
                } catch (java.util.concurrent.ExecutionException
                         | java.util.concurrent.TimeoutException e) {
                    log.debug("Job child {} did not exit before deadline", child.pid());
                }
            }
            if (process.isAlive()) process.destroyForcibly();
            try {
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    log.warn("Training process {} still alive after cancellation", process.pid());
                }
            } catch (InterruptedException e) {
                interrupted = true;
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
