package fr.spectra.cleaning;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Implémentation locale de {@link CleaningSource} (L2-3).
 * Reprend les contrôles de racine de LocalFolderConnector, sans ses limites d'extensions,
 * de profondeur, de taille ou de nombre de documents.
 */
@Component
public class LocalCleaningSource implements CleaningSource {

    public static final int MAX_SUBFOLDERS_PER_LEVEL = 100;

    private final List<Path> allowedRoots;
    private final CleaningProperties properties;

    public LocalCleaningSource(
            @Value("${spectra.sources.local-roots:/app/sources}") String localRoots,
            CleaningProperties properties) {
        this.allowedRoots = Arrays.stream(localRoots.split(","))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .map(s -> Path.of(s).toAbsolutePath().normalize())
                .distinct()
                .toList();
        this.properties = properties;
    }

    @Override
    public CleaningModels.SourceType sourceType() {
        return CleaningModels.SourceType.LOCAL;
    }

    @Override
    public List<RootInfo> listRoots() {
        List<RootInfo> result = new ArrayList<>();
        Map<Path, CleaningProperties.RootConfig> configuredByPath = new LinkedHashMap<>();
        for (CleaningProperties.RootConfig rc : properties.getRoots()) {
            if (rc.getPath() != null && !rc.getPath().isBlank()) {
                configuredByPath.put(Path.of(rc.getPath()).toAbsolutePath().normalize(), rc);
            }
        }
        // Configured roots that fall under allowedRoots first
        Set<Path> emitted = new LinkedHashSet<>();
        for (Map.Entry<Path, CleaningProperties.RootConfig> entry : configuredByPath.entrySet()) {
            Path p = entry.getKey();
            if (!isUnderAllowedRootsNormalized(p)) continue;
            CleaningProperties.RootConfig rc = entry.getValue();
            boolean available = isReadableDirectoryUnderAllowedRoots(p);
            String label = rc.getLabel() != null && !rc.getLabel().isBlank()
                    ? rc.getLabel() : fallbackLabel(p);
            String displayPath = rc.getDisplayPath() != null && !rc.getDisplayPath().isBlank()
                    ? rc.getDisplayPath().trim() : null;
            result.add(new RootInfo(p.toString(), label, p.toString(), displayPath, displayPath != null, available));
            emitted.add(p);
        }
        // Any allowedRoot not explicitly listed in spectra.cleaning.roots
        for (Path root : allowedRoots) {
            if (emitted.contains(root)) continue;
            boolean available = isReadableDirectoryUnderAllowedRoots(root);
            result.add(new RootInfo(root.toString(), fallbackLabel(root), root.toString(), null, false, available));
        }
        return result;
    }

    @Override
    public FolderListResult listSubfolders(String parent, String q, int limit) {
        int cappedLimit = Math.max(1, Math.min(MAX_SUBFOLDERS_PER_LEVEL, limit));
        String needle = q != null && !q.isBlank() ? q.trim().toLowerCase(Locale.ROOT) : null;

        if (parent == null || parent.isBlank()) {
            List<FolderEntry> entries = new ArrayList<>();
            int total = 0;
            for (RootInfo r : listRoots()) {
                if (!r.available()) continue;
                if (needle != null && !r.label().toLowerCase(Locale.ROOT).contains(needle)) continue;
                total++;
                if (entries.size() < cappedLimit) {
                    entries.add(new FolderEntry(r.path(), r.label(), r.label(), hasChildDirectory(Path.of(r.path()))));
                }
            }
            return new FolderListResult(entries, total > cappedLimit, total);
        }

        Path validatedParent = resolveAndValidateFolder(parent);
        List<FolderEntry> matched = new ArrayList<>();
        int total = 0;
        try (Stream<Path> children = Files.list(validatedParent)) {
            List<Path> sorted = children
                    .filter(p -> !Files.isSymbolicLink(p) && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .toList();
            for (Path child : sorted) {
                Path realChild;
                try {
                    realChild = child.toRealPath();
                } catch (IOException e) {
                    continue;
                }
                if (!isRealPathUnderAllowedRoots(realChild)) continue;
                String name = child.getFileName().toString();
                if (needle != null && !name.toLowerCase(Locale.ROOT).contains(needle)) continue;
                total++;
                if (matched.size() < cappedLimit) {
                    matched.add(new FolderEntry(realChild.toString(), name, name, hasChildDirectory(realChild)));
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Impossible de lire le dossier demandé : " + e.getMessage(), e);
        }
        return new FolderListResult(matched, total > cappedLimit, total);
    }

    @Override
    public Path resolveAndValidateFolder(String folderPath) {
        if (folderPath == null || folderPath.isBlank()) {
            throw new IllegalArgumentException("Un chemin de dossier est requis");
        }
        Path requested = Path.of(folderPath).toAbsolutePath().normalize();
        if (!isUnderAllowedRootsNormalized(requested)) {
            throw new IllegalArgumentException("Dossier hors des racines autorisées");
        }
        if (Files.isSymbolicLink(requested)) {
            throw new IllegalArgumentException("Les liens symboliques ne sont pas autorisés comme dossier racine");
        }
        Path real;
        try {
            real = requested.toRealPath();
        } catch (IOException e) {
            throw new IllegalArgumentException("Dossier introuvable ou inaccessible");
        }
        if (!isRealPathUnderAllowedRoots(real)) {
            throw new IllegalArgumentException("Dossier hors des racines autorisées (après résolution)");
        }
        if (!Files.isDirectory(real) || !Files.isReadable(real)) {
            throw new IllegalArgumentException("Dossier inaccessible en lecture");
        }
        return real;
    }

    @Override
    public void walk(Path validatedRoot, List<String> excludePatterns, BooleanSupplier cancelled, WalkVisitor visitor) throws IOException {
        List<PathMatcher> matchers = buildMatchers(excludePatterns);
        Files.walkFileTree(validatedRoot, EnumSet.noneOf(FileVisitOption.class), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (cancelled.getAsBoolean()) return FileVisitResult.TERMINATE;
                if (!dir.equals(validatedRoot)) {
                    if (attrs.isSymbolicLink()) return FileVisitResult.SKIP_SUBTREE;
                    try {
                        if (!dir.toRealPath().startsWith(validatedRoot)) return FileVisitResult.SKIP_SUBTREE;
                    } catch (IOException e) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    String rel = toUnixRelative(validatedRoot, dir);
                    if (isExcluded(rel, matchers)) return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (cancelled.getAsBoolean()) return FileVisitResult.TERMINATE;
                if (attrs.isSymbolicLink() || !attrs.isRegularFile()) return FileVisitResult.CONTINUE;
                String rel = toUnixRelative(validatedRoot, file);
                if (isExcluded(rel, matchers)) return FileVisitResult.CONTINUE;

                String fileName = file.getFileName().toString();
                String ext = extractExtension(fileName);
                String fileKey = attrs.fileKey() != null ? attrs.fileKey().toString() : null;
                Instant modified = attrs.lastModifiedTime() != null ? attrs.lastModifiedTime().toInstant() : null;

                Path realFile;
                try {
                    realFile = file.toRealPath();
                    if (!realFile.startsWith(validatedRoot)) {
                        // Symlink/junction escaping allowed root: silently skip for security
                        return FileVisitResult.CONTINUE;
                    }
                } catch (IOException e) {
                    boolean cont = visitor.onFile(new WalkedFile(
                            rel, file.toAbsolutePath().normalize().toString(), fileName, ext,
                            attrs.size(), modified, fileKey, true, "Chemin réel inaccessible"));
                    return cont ? FileVisitResult.CONTINUE : FileVisitResult.TERMINATE;
                }

                boolean unreadable = !Files.isReadable(realFile);
                boolean cont = visitor.onFile(new WalkedFile(
                        rel, realFile.toString(), fileName, ext,
                        attrs.size(), modified, fileKey, unreadable, unreadable ? "Accès refusé en lecture" : null));
                return cont ? FileVisitResult.CONTINUE : FileVisitResult.TERMINATE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                if (cancelled.getAsBoolean()) return FileVisitResult.TERMINATE;
                String rel = toUnixRelative(validatedRoot, file);
                if (isExcluded(rel, matchers)) return FileVisitResult.CONTINUE;
                String fileName = file.getFileName() != null ? file.getFileName().toString() : rel;
                boolean cont = visitor.onFile(new WalkedFile(
                        rel, file.toAbsolutePath().normalize().toString(), fileName, extractExtension(fileName),
                        0L, null, null, true, exc != null ? exc.getClass().getSimpleName() : "IOException"));
                return cont ? FileVisitResult.CONTINUE : FileVisitResult.TERMINATE;
            }
        });
    }

    @Override
    public InputStream openStream(Path file) throws IOException {
        return Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
    }

    @Override
    public Optional<String> resolveDisplayPath(String serverPath) {
        if (serverPath == null || serverPath.isBlank()) return Optional.empty();
        Path target = Path.of(serverPath).toAbsolutePath().normalize();
        // Match longest configured root path first
        List<CleaningProperties.RootConfig> sortedRoots = properties.getRoots().stream()
                .filter(r -> r.getPath() != null && !r.getPath().isBlank()
                        && r.getDisplayPath() != null && !r.getDisplayPath().isBlank())
                .sorted(Comparator.comparingInt((CleaningProperties.RootConfig r) -> r.getPath().length()).reversed())
                .toList();
        for (CleaningProperties.RootConfig rc : sortedRoots) {
            Path rootPath = Path.of(rc.getPath()).toAbsolutePath().normalize();
            Path realRoot = rootPath;
            try { if (Files.exists(rootPath)) realRoot = rootPath.toRealPath(); } catch (IOException ignored) {}
            Path matchedRoot = target.startsWith(realRoot) ? realRoot
                    : (target.startsWith(rootPath) ? rootPath : null);
            if (matchedRoot != null) {
                String rel = matchedRoot.relativize(target).toString();
                String base = rc.getDisplayPath().trim();
                boolean windowsStyle = base.contains("\\");
                String sep = windowsStyle ? "\\" : "/";
                String normalizedRel = windowsStyle ? rel.replace('/', '\\') : rel.replace('\\', '/');
                if (normalizedRel.isEmpty()) return Optional.of(base);
                String trimmedBase = base.endsWith(sep) ? base.substring(0, base.length() - 1) : base;
                return Optional.of(trimmedBase + sep + normalizedRel);
            }
        }
        return Optional.empty();
    }

    /**
     * Emplacement exact d'un fichier local : chemin du poste si un display-path le couvre, sinon chemin
     * complet du serveur. Un chemin relatif précédé du libellé du dossier n'ouvrait rien nulle part.
     */
    public String locationOf(String serverPath, String folderLabel, String relativePath) {
        return resolveDisplayPath(serverPath).orElseGet(() -> {
            if (serverPath != null && !serverPath.isBlank()) return serverPath;
            return folderLabel == null || folderLabel.isEmpty() ? relativePath : folderLabel + "/" + relativePath;
        });
    }

    /** Les emplacements de ce dossier sont des chemins du serveur, inutilisables depuis un poste. */
    public boolean hasServerPathsOnly(CleaningScanFolderEntity folder) {
        return folder.getSourceType() == CleaningModels.SourceType.LOCAL
                && resolveDisplayPath(folder.getFolderPath()).isEmpty();
    }

    public String labelForFolder(Path validatedFolder) {
        for (CleaningProperties.RootConfig rc : properties.getRoots()) {
            if (rc.getPath() == null || rc.getPath().isBlank()) continue;
            Path p = Path.of(rc.getPath()).toAbsolutePath().normalize();
            try {
                if (Files.exists(p) && p.toRealPath().equals(validatedFolder)
                        && rc.getLabel() != null && !rc.getLabel().isBlank()) {
                    return rc.getLabel();
                }
            } catch (IOException ignored) {}
        }
        Path name = validatedFolder.getFileName();
        return name != null ? name.toString() : validatedFolder.toString();
    }

    private boolean isUnderAllowedRootsNormalized(Path requested) {
        return allowedRoots.stream().anyMatch(requested::startsWith);
    }

    private boolean isRealPathUnderAllowedRoots(Path real) {
        for (Path candidate : allowedRoots) {
            try {
                if (Files.isDirectory(candidate) && real.startsWith(candidate.toRealPath())) {
                    return true;
                }
            } catch (IOException ignored) {}
        }
        return false;
    }

    private boolean isReadableDirectoryUnderAllowedRoots(Path p) {
        try {
            if (!Files.isDirectory(p) || Files.isSymbolicLink(p) || !Files.isReadable(p)) return false;
            return isRealPathUnderAllowedRoots(p.toRealPath());
        } catch (IOException e) {
            return false;
        }
    }

    private boolean hasChildDirectory(Path dir) {
        try (Stream<Path> s = Files.list(dir)) {
            return s.anyMatch(p -> !Files.isSymbolicLink(p) && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS));
        } catch (IOException e) {
            return false;
        }
    }

    private static String fallbackLabel(Path p) {
        Path fn = p.getFileName();
        return fn != null ? fn.toString() : p.toString();
    }

    private static String toUnixRelative(Path root, Path target) {
        return root.relativize(target).toString().replace('\\', '/');
    }

    private static String extractExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot == fileName.length() - 1) return "";
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static List<PathMatcher> buildMatchers(List<String> patterns) {
        if (patterns == null || patterns.isEmpty()) return List.of();
        FileSystem fs = FileSystems.getDefault();
        List<PathMatcher> out = new ArrayList<>();
        for (String p : patterns) {
            if (p == null || p.isBlank()) continue;
            String trimmed = p.trim();
            try {
                out.add(fs.getPathMatcher("glob:" + trimmed));
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static boolean isExcluded(String unixRelPath, List<PathMatcher> matchers) {
        if (matchers.isEmpty()) return false;
        Path p = Path.of(unixRelPath);
        Path fileName = p.getFileName();
        for (PathMatcher m : matchers) {
            if (m.matches(p) || (fileName != null && m.matches(fileName))) return true;
        }
        return false;
    }
}
