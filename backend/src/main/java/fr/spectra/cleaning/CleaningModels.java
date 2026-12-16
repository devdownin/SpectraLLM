package fr.spectra.cleaning;

/**
 * Enums et constantes partagées du module Désherber (§4.7, §4.9, §4.10).
 */
public final class CleaningModels {

    private CleaningModels() {}

    public static final String ALGORITHM_VERSION = "2.0.0";

    public enum ScanStatus {
        PENDING, RUNNING, COMPLETED, PARTIAL, FAILED, CANCELLED, INTERRUPTED
    }

    public enum ScanPhase {
        INVENTORY, HASHING, TEXT, VERSIONS, PLANNING
    }

    public enum SourceType {
        LOCAL, SHAREPOINT
    }

    public enum FolderStatus {
        PENDING, COMPLETED, PARTIAL, FAILED
    }

    public enum FileIssue {
        EMPTY, TEMPORARY, UNREADABLE, CHANGED_DURING_SCAN, NO_TEXT, TEXT_TOO_SHORT
    }

    public enum Suggestion {
        KEEP, REMOVE_CANDIDATE, REVIEW, TO_ARCHIVE, NOT_ASSESSED, NO_ACTION
    }

    public enum ChoiceSource {
        RULE, USER
    }

    public enum RelationType {
        SAME_TEXT, SAME_OFFICE_CONTENT, NEAR_COPY
    }

    public enum FamilyMembership {
        CONFIRMED_BY_RULE, POSSIBLE
    }

    public enum OrderStatus {
        ESTABLISHED, PROBABLE, UNKNOWN
    }

    public enum FamilyUserStatus {
        PENDING, CONFIRMED, REJECTED
    }

    public enum VersionRole {
        CURRENT, OLD, UNORDERED
    }

    /** Décisions humaines conservées d'un scan à l'autre (P2 — §6). */
    public enum HumanDecision {
        KEEP, REMOVE_PLANNED, IGNORE_GROUP, VERSION_OF, NOT_A_VERSION
    }

    /** Statut d'application d'une décision humaine sur un fichier d'un scan (P2 — §6). */
    public enum DecisionCarryStatus {
        CARRIED_OVER, NEEDS_REVIEW, VALIDATED
    }

    /** Verdict structuré retourné par l'aide facultative du modèle (P2 — §6). */
    public enum LlmVerdict {
        VERSION, DOCUMENTS_DISTINCTS, MISE_EN_FORME, INDETERMINE
    }

    /** Ordre éventuel suggéré par le modèle pour un verdict VERSION (P2 — §6). */
    public enum LlmSuggestedOrder {
        LEFT_NEWER, RIGHT_NEWER, UNKNOWN
    }
}
