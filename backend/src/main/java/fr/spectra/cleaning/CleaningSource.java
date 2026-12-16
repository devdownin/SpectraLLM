package fr.spectra.cleaning;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Abstraction commune aux sources du module Désherber (§4.16.1) :
 * dossiers locaux (Lot 2) puis SharePoint Online (Lot 3).
 */
public interface CleaningSource {

    record RootInfo(
            String id,
            String label,
            String path,
            String displayPath,
            boolean hasDisplayPath,
            boolean available
    ) {}

    record FolderEntry(
            String path,
            String name,
            String label,
            boolean hasChildren
    ) {}

    record FolderListResult(
            List<FolderEntry> folders,
            boolean truncated,
            int totalDirectChildren
    ) {}

    record WalkedFile(
            String relativePath,
            String realPath,
            String fileName,
            String extension,
            long sizeBytes,
            Instant modifiedAt,
            String fileKey,
            boolean unreadable,
            String error
    ) {}

    @FunctionalInterface
    interface WalkVisitor {
        /** @return false to stop walking early (e.g. max-files reached or cancelled). */
        boolean onFile(WalkedFile file);
    }

    CleaningModels.SourceType sourceType();

    List<RootInfo> listRoots();

    FolderListResult listSubfolders(String parent, String q, int limit);

    Path resolveAndValidateFolder(String folderPath);

    void walk(Path validatedRoot, List<String> excludePatterns, BooleanSupplier cancelled, WalkVisitor visitor) throws IOException;

    InputStream openStream(Path file) throws IOException;

    Optional<String> resolveDisplayPath(String serverPath);
}
