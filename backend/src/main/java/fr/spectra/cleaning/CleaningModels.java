package fr.spectra.cleaning;

/**
 * Enums et constantes partagées du module Désherber (§4.7, §4.9, §4.10).
 */
public final class CleaningModels {

    private CleaningModels() {}

    public static final String ALGORITHM_VERSION = "1.2.0";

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
}
