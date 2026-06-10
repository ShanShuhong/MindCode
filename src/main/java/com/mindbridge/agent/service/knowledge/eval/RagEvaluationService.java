package com.mindbridge.agent.service.knowledge.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.mindbridge.agent.service.knowledge.KnowledgeService;
import com.mindbridge.agent.service.knowledge.SearchResult;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.DecimalFormat;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

@Service
public class RagEvaluationService {

    private static final DecimalFormat DECIMAL_FORMAT = new DecimalFormat("0.0000");

    private final KnowledgeService knowledgeService;
    private final ObjectMapper objectMapper;
    private final DefaultResourceLoader resourceLoader = new DefaultResourceLoader();

    public RagEvaluationService(KnowledgeService knowledgeService, ObjectMapper objectMapper) {
        this.knowledgeService = knowledgeService;
        this.objectMapper = objectMapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
    }

    public RagEvalReport evaluate(String datasetLocation, int topK) {
        List<RagEvalCase> cases = loadDataset(datasetLocation);

        List<RagEvalCaseResult> results = cases.stream()
                .map(testCase -> evaluateCase(testCase, topK))
                .toList();
        double total = Math.max(1, results.size());
        List<RagEvalCaseResult> hits = results.stream()
                .filter(RagEvalCaseResult::hit)
                .toList();
        //todo  假如有 3 个命中用例，它们的第一个相关结果分别排在第 2 位、第 1 位、第 4 位：  (2 + 1 + 4) / 3 = 2.33  这个值 越小越好，理想值是 1.0——意味着每次检索的第一个相关结果都排在第 1 位，用户一眼就能看到最相关的信息。值越大，说明用户需要往下翻更多条才能找到想要的结果。
        double averageFirstRelevantRank = hits.isEmpty()
                ? 0.0
                : hits.stream().mapToInt(RagEvalCaseResult::firstRelevantRank).average().orElse(0.0);
        return new RagEvalReport(
                Instant.now(),
                datasetLocation,
                topK,
                results.size(),
                average(results, RagEvalCaseResult::recallAtK, total),
                average(results, RagEvalCaseResult::precisionAtK, total),
                average(results, RagEvalCaseResult::reciprocalRank, total),
                average(results, RagEvalCaseResult::ndcgAtK, total),
                hits.size() / total,
                averageFirstRelevantRank,
                results);
    }

    public void writeReport(RagEvalReport report, String outputPath) {
        if (outputPath == null || outputPath.isBlank()) {
            return;
        }
        try {
            Path path = Path.of(outputPath);
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            objectMapper.writeValue(path.toFile(), report);
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to write RAG evaluation report: " + outputPath, exception);
        }
    }

    public String formatSummary(RagEvalReport report) {
        return """
                RAG evaluation completed.
                dataset=%s
                cases=%d
                topK=%d
                recall@K=%s
                precision@K=%s
                mrr=%s
                ndcg@K=%s
                hitRate=%s
                averageFirstRelevantRank=%s
                """.formatted(
                report.dataset(),
                report.totalCases(),
                report.topK(),
                DECIMAL_FORMAT.format(report.recallAtK()),
                DECIMAL_FORMAT.format(report.precisionAtK()),
                DECIMAL_FORMAT.format(report.mrr()),
                DECIMAL_FORMAT.format(report.ndcgAtK()),
                DECIMAL_FORMAT.format(report.hitRate()),
                DECIMAL_FORMAT.format(report.averageFirstRelevantRank()));
    }

    private RagEvalCaseResult evaluateCase(RagEvalCase testCase, int topK) {
        List<SearchResult> results = knowledgeService.retrieve(testCase.question(), topK);
        Set<String> relevantSources = lowerSet(testCase.expectedSources());
        List<String> relevantTerms = lowerList(testCase.expectedTerms());
        List<RagRetrievedItem> retrieved = new ArrayList<>();
        int firstRelevantRank = 0;
        int relevantCount = 0;
        for (int i = 0; i < results.size(); i++) {
            SearchResult result = results.get(i);
            boolean relevant = isRelevant(result, relevantSources, relevantTerms);
            if (relevant) {
                relevantCount++;
                if (firstRelevantRank == 0) {
                    firstRelevantRank = i + 1;
                }
            }
            retrieved.add(new RagRetrievedItem(
                    i + 1,
                    result.chunkId(),
                    result.source(),
                    result.score(),
                    relevant,
                    preview(result.content())));
        }
        boolean hit = firstRelevantRank > 0;
        double precisionAtK = topK <= 0 ? 0.0 : relevantCount / (double) topK;
        double recallAtK = hit ? 1.0 : 0.0;
        double reciprocalRank = hit ? 1.0 / firstRelevantRank : 0.0;
        double ndcgAtK = ndcg(retrieved);
        return new RagEvalCaseResult(
                testCase.id(),
                testCase.question(),
                safeList(testCase.expectedSources()),
                safeList(testCase.expectedTerms()),
                retrieved,
                hit,
                firstRelevantRank,
                recallAtK,
                precisionAtK,
                reciprocalRank,
                ndcgAtK);
    }

    /**
     * 读取测试集的数据，并且转化为Java对象
     * @param datasetLocation
     * @return
     */
    private List<RagEvalCase> loadDataset(String datasetLocation) {
        try {
            Resource resource = resourceLoader.getResource(datasetLocation);
            try (InputStream inputStream = resource.getInputStream()) {
                return objectMapper.readValue(inputStream, new TypeReference<>() {
                });
            }
        } catch (Exception exception) {
            throw new IllegalArgumentException("Failed to load RAG evaluation dataset: " + datasetLocation, exception);
        }
    }

//    private boolean isRelevant(SearchResult result, Set<String> expectedSources, List<String> expectedTerms) {
//        // 第一优先级：来源匹配
//        String source = result.source() == null ? "" : result.source().toLowerCase(Locale.ROOT);
//        if (!expectedSources.isEmpty() && expectedSources.contains(source)) {
//            return true;// 只要来源在 expectedSources 中就判定为相关
//        }
//        // 第二优先级：关键词匹配（兜底）
//        String content = result.content() == null ? "" : result.content().toLowerCase(Locale.ROOT);
//        return expectedTerms.stream()
//                .filter(term -> term.length() >= 2) // 过滤掉过短的单字符
//                .anyMatch(content::contains);// 内容中命中任意一个就算相关
//    }


    private boolean isRelevant(SearchResult result, Set<String> expectedSources, List<String> expectedTerms) {
        String source = result.source() == null ? "" : result.source().toLowerCase(Locale.ROOT);
        String content = result.content() == null ? "" : result.content().toLowerCase(Locale.ROOT);

        double sourceScore = expectedSources != null
                && !expectedSources.isEmpty()
                && expectedSources.contains(source)
                ? 1.0
                : 0.0;

        List<String> validTerms = expectedTerms == null
                ? List.of()
                : expectedTerms.stream()
                .map(term -> term.toLowerCase(Locale.ROOT))
                .filter(term -> term.length() >= 2)
                .distinct()
                .toList();

        double termScore = 0.0;
        if (!validTerms.isEmpty()) {
            long matched = validTerms.stream()
                    .filter(content::contains)
                    .count();
            termScore = matched / (double) validTerms.size();
        }

        double finalScore = 0.3 * sourceScore + 0.7 * termScore;

        return finalScore >= 0.6;
    }

    private double ndcg(List<RagRetrievedItem> retrieved) {
        double dcg = 0.0;
        int relevant = 0;
        for (int i = 0; i < retrieved.size(); i++) {
            if (retrieved.get(i).relevant()) {
                relevant++;
                dcg += 1.0 / Math.log(i + 2.0);
            }
        }
        if (relevant == 0) {
            return 0.0;
        }
        double ideal = 0.0;
        for (int i = 0; i < relevant; i++) {
            ideal += 1.0 / Math.log(i + 2.0);
        }
        return dcg / ideal;
    }

    private double average(
            List<RagEvalCaseResult> results,
            java.util.function.ToDoubleFunction<RagEvalCaseResult> function,
            double denominator
    ) {
        return results.stream().mapToDouble(function).sum() / denominator;
    }

    private Set<String> lowerSet(List<String> values) {
        return new HashSet<>(lowerList(values));
    }

    private List<String> lowerList(List<String> values) {
        return safeList(values).stream()
                .map(value -> value.toLowerCase(Locale.ROOT))
                .toList();
    }

    private List<String> safeList(List<String> values) {
        return values == null ? List.of() : values;
    }

    private String preview(String content) {
        if (content == null) {
            return "";
        }
        String compact = content.replaceAll("\\s+", " ").trim();
        return compact.length() > 160 ? compact.substring(0, 160) : compact;
    }
}
