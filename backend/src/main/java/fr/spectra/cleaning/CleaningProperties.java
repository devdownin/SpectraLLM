package fr.spectra.cleaning;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * Configuration du module Désherber (§4.13). Désactivé par défaut.
 */
@ConfigurationProperties(prefix = "spectra.cleaning")
public class CleaningProperties {

    private static final Logger log = LoggerFactory.getLogger(CleaningProperties.class);

    public static final List<String> DEFAULT_TEMPORARY_PATTERNS =
            List.of("~$*", "*.tmp", ".DS_Store", "Thumbs.db");

    private boolean enabled = false;
    private List<RootConfig> roots = List.of();
    private int maxFolders = 20;
    private int maxFiles = 200_000;
    private int maxExtractionSizeMb = 50;
    private int extractionTimeoutSeconds = 60;
    private int concurrency = 2;
    private double similarityThreshold = 0.85;
    private int minWords = 50;
    private double versionSimilarityThreshold = 0.50;
    private int maxFamilySize = 30;
    private int scanRetentionDays = 30;
    private List<String> temporaryPatterns = DEFAULT_TEMPORARY_PATTERNS;
    private SharePointProperties sharepoint = new SharePointProperties();
    private LlmAssistProperties llmAssist = new LlmAssistProperties();

    public static class LlmAssistProperties {
        private boolean enabled = false;
        private int maxPromptChars = 6000;
        private int cacheMaxEntries = 2000;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getMaxPromptChars() { return maxPromptChars > 500 ? maxPromptChars : 6000; }
        public void setMaxPromptChars(int maxPromptChars) { this.maxPromptChars = maxPromptChars; }
        public int getCacheMaxEntries() { return cacheMaxEntries > 0 ? cacheMaxEntries : 2000; }
        public void setCacheMaxEntries(int cacheMaxEntries) { this.cacheMaxEntries = cacheMaxEntries; }
    }

    public static class SharePointSiteConfig {
        private String url;
        private String label;

        public SharePointSiteConfig() {}
        public SharePointSiteConfig(String url, String label) { this.url = url; this.label = label; }
        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getLabel() { return label; }
        public void setLabel(String label) { this.label = label; }
    }

    public static class SharePointConnectionConfig {
        private String id;
        private String label;
        private String tenantId;
        private String clientId;
        /** Nom de la variable d'environnement contenant le secret Entra ID (jamais la valeur en clair). */
        private String secretEnv;
        /**
         * Nom de la variable d'environnement désignant le certificat Entra ID et sa clé privée : chemin d'un
         * fichier PEM, ou PEM (en clair ou en Base64). Utilisé si le secret n'est pas renseigné.
         */
        private String certificateEnv;
        private List<SharePointSiteConfig> sites = List.of();

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getLabel() { return label; }
        public void setLabel(String label) { this.label = label; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String tenantId) { this.tenantId = tenantId; }
        public String getClientId() { return clientId; }
        public void setClientId(String clientId) { this.clientId = clientId; }
        public String getSecretEnv() { return secretEnv; }
        public void setSecretEnv(String secretEnv) { this.secretEnv = secretEnv; }
        public String getCertificateEnv() { return certificateEnv; }
        public void setCertificateEnv(String certificateEnv) { this.certificateEnv = certificateEnv; }
        public List<SharePointSiteConfig> getSites() { return sites != null ? sites : List.of(); }
        public void setSites(List<SharePointSiteConfig> sites) { this.sites = sites; }
    }

    public static class SharePointProperties {
        private boolean enabled = false;
        private int concurrency = 2;
        private String graphBaseUrl = "https://graph.microsoft.com/v1.0";
        private String tokenEndpointTemplate = "https://login.microsoftonline.com/{tenantId}/oauth2/v2.0/token";
        private long retryBaseDelayMs = 1000L;
        /** Seuil d'alerte : nombre de versions natives SharePoint à partir duquel un fichier est signalé (0 = désactivé). */
        private int versionAlertThreshold = 100;
        private List<SharePointConnectionConfig> connections = List.of();

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getConcurrency() { return Math.max(1, concurrency); }
        public void setConcurrency(int concurrency) { this.concurrency = concurrency; }
        public String getGraphBaseUrl() { return graphBaseUrl != null ? graphBaseUrl : "https://graph.microsoft.com/v1.0"; }
        public void setGraphBaseUrl(String graphBaseUrl) { this.graphBaseUrl = graphBaseUrl; }
        public String getTokenEndpointTemplate() {
            return tokenEndpointTemplate != null ? tokenEndpointTemplate : "https://login.microsoftonline.com/{tenantId}/oauth2/v2.0/token";
        }
        public void setTokenEndpointTemplate(String tokenEndpointTemplate) { this.tokenEndpointTemplate = tokenEndpointTemplate; }
        public long getRetryBaseDelayMs() { return Math.max(0L, retryBaseDelayMs); }
        public void setRetryBaseDelayMs(long retryBaseDelayMs) { this.retryBaseDelayMs = retryBaseDelayMs; }
        public int getVersionAlertThreshold() { return Math.max(0, versionAlertThreshold); }
        public void setVersionAlertThreshold(int versionAlertThreshold) { this.versionAlertThreshold = versionAlertThreshold; }
        public List<SharePointConnectionConfig> getConnections() { return connections != null ? connections : List.of(); }
        public void setConnections(List<SharePointConnectionConfig> connections) { this.connections = connections; }
    }

    public static class RootConfig {
        private String path;
        private String label;
        private String displayPath;

        public RootConfig() {}

        public RootConfig(String path, String label, String displayPath) {
            this.path = path;
            this.label = label;
            this.displayPath = displayPath;
        }

        public String getPath() { return path; }
        public void setPath(String path) { this.path = path; }
        public String getLabel() { return label; }
        public void setLabel(String label) { this.label = label; }
        public String getDisplayPath() { return displayPath; }
        public void setDisplayPath(String displayPath) { this.displayPath = displayPath; }
    }

    @PostConstruct
    void validateDisplayPaths() {
        if (!enabled) return;
        if (roots == null || roots.isEmpty()) {
            log.warn("Module Désherber activé sans racines nommées (spectra.cleaning.roots) : display-path manquant pour les exports poste.");
            return;
        }
        for (RootConfig root : roots) {
            if (root.getDisplayPath() == null || root.getDisplayPath().isBlank()) {
                log.warn("Module Désherber : display-path manquant pour la racine '{}' — les emplacements exportés ne seront pas directement ouvrables depuis un poste.",
                        root.getLabel() != null ? root.getLabel() : "(sans libellé)");
            }
        }
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public List<RootConfig> getRoots() { return roots != null ? roots : List.of(); }
    public void setRoots(List<RootConfig> roots) { this.roots = roots; }
    public int getMaxFolders() { return maxFolders > 0 ? maxFolders : 20; }
    public void setMaxFolders(int maxFolders) { this.maxFolders = maxFolders; }
    public int getMaxFiles() { return maxFiles > 0 ? maxFiles : 200_000; }
    public void setMaxFiles(int maxFiles) { this.maxFiles = maxFiles; }
    public int getMaxExtractionSizeMb() { return maxExtractionSizeMb > 0 ? maxExtractionSizeMb : 50; }
    public void setMaxExtractionSizeMb(int maxExtractionSizeMb) { this.maxExtractionSizeMb = maxExtractionSizeMb; }
    public int getExtractionTimeoutSeconds() { return extractionTimeoutSeconds > 0 ? extractionTimeoutSeconds : 60; }
    public void setExtractionTimeoutSeconds(int extractionTimeoutSeconds) { this.extractionTimeoutSeconds = extractionTimeoutSeconds; }
    public int getConcurrency() { return Math.max(1, concurrency); }
    public void setConcurrency(int concurrency) { this.concurrency = concurrency; }
    public double getSimilarityThreshold() { return similarityThreshold; }
    public void setSimilarityThreshold(double similarityThreshold) { this.similarityThreshold = similarityThreshold; }
    public int getMinWords() { return minWords > 0 ? minWords : 50; }
    public void setMinWords(int minWords) { this.minWords = minWords; }
    public double getVersionSimilarityThreshold() { return versionSimilarityThreshold; }
    public void setVersionSimilarityThreshold(double versionSimilarityThreshold) { this.versionSimilarityThreshold = versionSimilarityThreshold; }
    public int getMaxFamilySize() { return maxFamilySize > 0 ? maxFamilySize : 30; }
    public void setMaxFamilySize(int maxFamilySize) { this.maxFamilySize = maxFamilySize; }
    public int getScanRetentionDays() { return Math.max(0, scanRetentionDays); }
    public void setScanRetentionDays(int scanRetentionDays) { this.scanRetentionDays = scanRetentionDays; }
    public List<String> getTemporaryPatterns() {
        return temporaryPatterns != null && !temporaryPatterns.isEmpty()
                ? temporaryPatterns : DEFAULT_TEMPORARY_PATTERNS;
    }
    public void setTemporaryPatterns(List<String> temporaryPatterns) { this.temporaryPatterns = temporaryPatterns; }
    public SharePointProperties getSharepoint() {
        return sharepoint != null ? sharepoint : new SharePointProperties();
    }
    public void setSharepoint(SharePointProperties sharepoint) { this.sharepoint = sharepoint; }
    public LlmAssistProperties getLlmAssist() {
        return llmAssist != null ? llmAssist : new LlmAssistProperties();
    }
    public void setLlmAssist(LlmAssistProperties llmAssist) { this.llmAssist = llmAssist; }
}
