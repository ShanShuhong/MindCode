package com.mindbridge.agent.service;

import com.mindbridge.agent.config.MindBridgeProperties;
import com.mindbridge.agent.domain.PsychologicalReport;
import com.mindbridge.agent.domain.ToolStatus;
import com.mindbridge.agent.repository.PsychologicalReportRepository;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(1)
/**
 * 启动补偿扫描：找出重启后遗留在 PENDING 或 FAILED（未达重试上限）状态的报告并重新提交工具链。
 *
 * <p>在 {@code DataInitializer}（{@code HIGHEST_PRECEDENCE}）之后、
 * {@code RagEvaluationRunner}（{@code LOWEST_PRECEDENCE}）之前执行。</p>
 */
public class ToolChainCompensationRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(
            ToolChainCompensationRunner.class);

    private final PsychologicalReportRepository reportRepository;
    private final ToolOrchestrationService toolOrchestrationService;
    private final MindBridgeProperties properties;

    public ToolChainCompensationRunner(
            PsychologicalReportRepository reportRepository,
            ToolOrchestrationService toolOrchestrationService,
            MindBridgeProperties properties) {
        this.reportRepository = reportRepository;
        this.toolOrchestrationService = toolOrchestrationService;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) {
        int maxRetries = properties.getMcp().getToolChain().getMaxRetries();

        // 1. PENDING 报告：上次运行时工具链尚未执行或中途崩溃
        List<PsychologicalReport> pendingReports =
                reportRepository.findByExcelStatus(ToolStatus.PENDING);
        if (!pendingReports.isEmpty()) {
            log.info("Found {} PENDING reports after restart,"
                    + " re-submitting to tool chain", pendingReports.size());
            for (PsychologicalReport report : pendingReports) {
                log.info("Re-submitting PENDING reportId={} after restart compensation",
                        report.getId());
                toolOrchestrationService.handleAsync(report.getId());
            }
        }

        // 2. FAILED 报告（未达重试上限）：上次运行时失败，重启后立即重试
        List<PsychologicalReport> failedReports =
                reportRepository.findByExcelStatusAndRetryCountLessThan(
                        ToolStatus.FAILED, maxRetries);
        if (!failedReports.isEmpty()) {
            log.info("Found {} FAILED reports (retryCount < {}) after restart,"
                    + " re-submitting via retry", failedReports.size(), maxRetries);
            for (PsychologicalReport report : failedReports) {
                log.info("Retrying FAILED reportId={} (retryCount={}) after restart",
                        report.getId(), report.getRetryCount());
                toolOrchestrationService.retryAsync(report.getId());
            }
        }
    }
}
