package com.mindbridge.agent.service.agent;

import com.mindbridge.agent.domain.IntentType;
import com.mindbridge.agent.domain.RiskLevel;
import com.mindbridge.agent.service.PsychologicalAssessmentService;
import com.mindbridge.agent.service.PsychologyAssessment;
import org.springframework.stereotype.Component;

/**
 * 风险守护 Agent。
 *
 * <p>负责后台心理状态评估和高风险硬兜底；安全判断不能完全交给自由生成模型。</p>
 */
@Component
public class RiskGuardianAgent implements MindBridgeAgent {

    private final PsychologicalAssessmentService assessmentService;

    public RiskGuardianAgent(PsychologicalAssessmentService assessmentService) {
        this.assessmentService = assessmentService;
    }

    @Override
    public AgentName name() {
        return AgentName.RISK_GUARDIAN_AGENT;
    }

    @Override
    public boolean supports(AgentContext context) {
        return context.knowledgeHandled()
                && !context.riskAssessed()
                && context.intent() != IntentType.CHAT;
    }

    @Override
    public AgentDecision act(AgentContext context) {
        // 模型现在会结合上下文做语义判断，不再用意图类型强制覆盖评估结果。
        // 关键词仅在模型不可用时作为 heuristic 兜底，正常路径信任模型判断。
        PsychologyAssessment assessment = assessmentService.assess(context.modelInput(), context.modelHistory());
        context.setAssessment(assessment);
        context.setRiskLevel(assessment.risk());
        context.markRiskAssessed();
        return AgentDecision.continueWith(
                AgentAction.ASSESS_RISK,
                "risk=%s, emotion=%s".formatted(assessment.risk(), assessment.emotion()));
    }
}
