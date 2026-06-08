package com.mindbridge.agent.service.knowledge.eval;

import java.util.List;

public record RagEvalCase(
        String id,
        String question,

        List<String> expectedSources,
        //期望检索结果中包含的关键词列表，用于判断一条检索结果是否"相关"
        List<String> expectedTerms
) {
}
