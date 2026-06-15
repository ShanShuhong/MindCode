package com.mindbridge.agent.service;

import com.mindbridge.agent.config.MindBridgeProperties;
import com.mindbridge.agent.domain.PsychologicalReport;
import com.mindbridge.agent.domain.ToolStatus;
import com.mindbridge.agent.repository.PsychologicalReportRepository;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
/**
 * 工具链定时补偿调度器。
 *
 * <p>周期性扫描数据库，找出长时间卡在 PENDING 状态或执行失败（FAILED）
 * 但未超过重试上限的报告，自动重新提交，实现运行时的故障自愈。</p>
 *
 * <h3>扫描策略</h3>
 * <ul>
 *   <li>PENDING：仅重试创建时间超过 {@code pendingThresholdSeconds} 的报告，
 *       避免与 ChatService.done 事件中刚提交的正常异步执行产生竞态。</li>
 *   <li>FAILED：重试所有 {@code retryCount < maxRetries} 的报告，
 *       通过 {@link ToolOrchestrationService#retryAsync(Long)} 重置状态后提交。</li>
 * </ul>
 */
public class ToolChainRetryScheduler {

    private static final Logger log = LoggerFactory.getLogger(
            ToolChainRetryScheduler.class);

    private final PsychologicalReportRepository reportRepository;
    private final ToolOrchestrationService toolOrchestrationService;
    private final MindBridgeProperties properties;

    public ToolChainRetryScheduler(
            PsychologicalReportRepository reportRepository,
            ToolOrchestrationService toolOrchestrationService,
            MindBridgeProperties properties) {
        this.reportRepository = reportRepository;
        this.toolOrchestrationService = toolOrchestrationService;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${mindbridge.mcp.tool-chain.fixed-delay-ms:300000}")
    public void scanAndRetry() {
        if (!properties.getMcp().getToolChain().isEnabled()) {
            return;
        }

        int maxRetries = properties.getMcp().getToolChain().getMaxRetries();
        long pendingThresholdSeconds = properties.getMcp().getToolChain()
                .getPendingThresholdSeconds();

        retryStuckPendingReports(pendingThresholdSeconds);
        retryFailedReports(maxRetries);
    }

    /**
     * 重试长时间卡在 PENDING 状态的报告。
     *
     * <p>这些报告可能是在 ChatService.done 中提交了 handleAsync，
     * 但线程池执行线程还没来得及处理就挂了，或线程池满导致任务被丢弃。</p>
     */
    private void retryStuckPendingReports(long thresholdSeconds) {
        Instant cutoff = Instant.now().minusSeconds(thresholdSeconds);
        List<PsychologicalReport> stuckPending =
                reportRepository.findByExcelStatusAndCreatedAtBefore(
                        ToolStatus.PENDING, cutoff);

        if (stuckPending.isEmpty()) {
            return;
        }

        log.info("Found {} PENDING reports stuck longer than {}s,"
                + " re-submitting", stuckPending.size(), thresholdSeconds);
        for (PsychologicalReport report : stuckPending) {
            log.info("Re-submitting stuck PENDING reportId={} created at {}",
                    report.getId(), report.getCreatedAt());
            toolOrchestrationService.handleAsync(report.getId());
        }
    }

    /**
     * 重试执行失败但未达重试上限的报告。
     *
     * <p>通过 {@code retryAsync} 重置状态后重新提交，
     * 内部会递增 retryCount 并在达到 maxRetries 后停止。</p>
     */
    private void retryFailedReports(int maxRetries) {
        List<PsychologicalReport> failedReports =
                reportRepository.findByExcelStatusAndRetryCountLessThan(
                        ToolStatus.FAILED, maxRetries);

        if (failedReports.isEmpty()) {
            return;
        }

        log.info("Found {} FAILED reports (retryCount < {}), submitting retry",
                failedReports.size(), maxRetries);
        for (PsychologicalReport report : failedReports) {
            log.info("Retrying FAILED reportId={} (retryCount={}/{})",
                    report.getId(), report.getRetryCount(), maxRetries);
            toolOrchestrationService.retryAsync(report.getId());
        }
    }
}
