package fr.spectra.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Enforces document identity after Chroma's deliberately broad legacy-compatible prefilter. */
final class FilteredVectorSearch {
    // Bound work even when many excluded homonyms precede the permitted documents.
    static final int MAX_CANDIDATES = 4096;

    private FilteredVectorSearch() {}

    static Map<String, Object> query(ChromaDbClient client, String collectionId, List<Float> embedding,
                                     int topN, RetrievalFilterResolver.ResolvedFilter filter) {
        return query(client, collectionId, embedding, topN, filter, true);
    }

    /** @param ranked {@code false} : sans le bonus GED natif de Qdrant, appliqué ensuite en Java. */
    static Map<String, Object> query(ChromaDbClient client, String collectionId, List<Float> embedding,
                                     int topN, RetrievalFilterResolver.ResolvedFilter filter, boolean ranked) {
        if (topN <= 0 || filter.matchesNothing()) return Map.of();
        var pilotResult = client.queryPilot(collectionId, embedding, topN, filter);
        if (pilotResult.isPresent()) return pilotResult.get();
        try {
            var result = queryChroma(client, collectionId, embedding, topN, filter,
                    ranked || !client.qdrantFormulaRankingEnabled());
            client.recordDenseSearch(client.vectorEngine(), "success");
            return result;
        } catch (RuntimeException e) {
            client.recordDenseSearch(client.vectorEngine(), "error");
            throw e;
        }
    }

    private static Map<String, Object> queryChroma(ChromaDbClient client, String collectionId, List<Float> embedding,
                                                   int topN, RetrievalFilterResolver.ResolvedFilter filter,
                                                   boolean ranked) {
        if (!filter.active()) {
            return ranked ? client.query(collectionId, embedding, topN)
                    : client.queryUnranked(collectionId, embedding, topN, null);
        }
        int requested = Math.min(topN, MAX_CANDIDATES);
        while (true) {
            Map<String, Object> where = "qdrant".equals(client.vectorEngine()) ? filter.qdrantWhere() : filter.chromaWhere();
            ChromaQueryResult raw = ChromaQueryResult.from(ranked
                    ? client.query(collectionId, embedding, requested, where)
                    : client.queryUnranked(collectionId, embedding, requested, where));
            List<String> texts = new ArrayList<>();
            List<Map<String, String>> metas = new ArrayList<>();
            List<Double> distances = new ArrayList<>();
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < raw.documents().size() && texts.size() < topN; i++) {
                Map<String, String> meta = raw.metadatas().get(i);
                if (!filter.accepts(meta.get("sha256"), meta.get("sourceFile"))) continue;
                texts.add(raw.documents().get(i));
                metas.add(meta);
                distances.add(raw.distances().get(i));
                ids.add(raw.ids().get(i));
            }
            if (texts.size() >= topN || raw.documents().size() < requested || requested == MAX_CANDIDATES) {
                return Map.of("documents", List.of(texts), "metadatas", List.of(metas),
                        "distances", List.of(distances), "ids", List.of(ids));
            }
            requested = Math.min(MAX_CANDIDATES, requested * 2);
        }
    }
}
