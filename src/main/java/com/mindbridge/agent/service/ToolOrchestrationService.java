package com.mindbridge.agent.service;

import com.mindbridge.agent.config.MindBridgeProperties;
import com.mindbridge.agent.domain.AlertRecord;
import com.mindbridge.agent.domain.PsychologicalReport;
import com.mindbridge.agent.domain.RiskLevel;
import com.mindbridge.agent.domain.ToolStatus;
import com.mindbridge.agent.repository.AlertRecordRepository;
import com.mindbridge.agent.repository.PsychologicalReportRepository;
import com.mindbridge.agent.service.mcp.AlertNotifier;
import com.mindbridge.agent.service.mcp.ExcelReportWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
/**
 * 后台工具编排服务。
 *
 * <p>心理报告生成后，按“写 Excel -> 高风险发预警”的顺序执行工具链并持久化状态。</p>
 *
 * <h3>异步路径（handleAsync）</h3>
 * <p>两阶段执行：Excel 写入在 DB 事务内完成；邮件发送在事务外进行，
 * 每个收件人的预警记录先落库再发 SMTP，最后更新结果，避免分布式事务问题。</p>
 *
 * <h3>同步路径（handle）</h3>
 * <p>保留 @Transactional 下的单事务执行，Excel 和邮件在同一事务内完成，
 * 供需要强一致性的直接调用场景使用。</p>
 */
public class ToolOrchestrationService {

    private static final Logger log = LoggerFactory.getLogger(ToolOrchestrationService.class);

    private final ExcelReportWriter excelReportWriter;
    private final AlertNotifier alertNotifier;
    private final PsychologicalReportRepository reportRepository;
    private final AlertRecordRepository alertRecordRepository;
    private final MindBridgeProperties properties;
    private final TaskExecutor mcpTaskExecutor;
    private final TransactionTemplate transactionTemplate;

    public ToolOrchestrationService(
            ExcelReportWriter excelReportWriter,
            AlertNotifier alertNotifier,
            PsychologicalReportRepository reportRepository,
            AlertRecordRepository alertRecordRepository,
            MindBridgeProperties properties,
            @Qualifier("mcpTaskExecutor")
            TaskExecutor mcpTaskExecutor,
            TransactionTemplate transactionTemplate
    ) {
        this.excelReportWriter = excelReportWriter;
        this.alertNotifier = alertNotifier;
        this.reportRepository = reportRepository;
        this.alertRecordRepository = alertRecordRepository;
        this.properties = properties;
        this.mcpTaskExecutor = mcpTaskExecutor;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * 异步执行工具链（Excel → 邮件预警）。
     *
     * <p>在独立线程池中运行，不阻塞调用方。两阶段设计：</p>
     * <ol>
     *   <li>Excel 写入在事务内完成，幂等检查防止重复执行</li>
     *   <li>邮件在事务外发送，每个收件人独立落库和重试</li>
     * </ol>
     */
    public void handleAsync(Long reportId) {
        mcpTaskExecutor.execute(() -> {
            boolean excelSucceeded;
            try {
                excelSucceeded = transactionTemplate.execute(
                        status -> handleExcelPhase(reportId));
            } catch (Exception ex) {
                // 事务自身失败（如 DB 不可用），原事务已回滚，
                // 这里用新事务写入 toolError，避免报告永远停在 PENDING。
                log.error("Tool chain DB phase failed for reportId={}", reportId, ex);
                persistErrorInNewTransaction(reportId,
                        "DB transaction error: " + shorten(ex.getMessage()));
                return;
            }

            if (excelSucceeded) {
                try {
                    doEmailPhase(reportId);
                } catch (Exception ex) {
                    log.error("Tool chain email phase failed for reportId={}", reportId, ex);
                    updateEmailStatusFallback(reportId, ToolStatus.FAILED,
                            shorten(ex.getMessage()));
                }
            }
        });
    }

    /**
     * 重试提交：将 FAILED 状态重置后再走异步工具链。
     *
     * <p>在独立事务中重置状态并递增重试次数，事务提交成功后再调用
     * {@link #handleAsync(Long)} 执行实际工具链。
     * 重试次数受 {@code mcp.tool-chain.max-retries} 限制。</p>
     *
     * @return {@code true} 如果已提交重试；{@code false} 如果已达重试上限或报告不存在
     */
    public boolean retryAsync(Long reportId) {
        Boolean prepared = transactionTemplate.execute(status -> {
            PsychologicalReport report = reportRepository.findById(reportId)
                    .orElse(null);
            if (report == null) {
                log.warn("retryAsync: report not found for reportId={}", reportId);
                return false;
            }

            int maxRetries = properties.getMcp().getToolChain().getMaxRetries();
            if (report.getRetryCount() >= maxRetries) {
                log.info("reportId={} reached maxRetries={}, giving up", reportId, maxRetries);
                return false;
            }

            // 将失败的环节重置回初始状态，复用 handleAsync 的幂等逻辑
            if (report.getExcelStatus() == ToolStatus.FAILED) {
                report.setExcelStatus(ToolStatus.PENDING);
                report.setEmailStatus(ToolStatus.SKIPPED);
            } else if (report.getEmailStatus() == ToolStatus.FAILED) {
                report.setEmailStatus(ToolStatus.SKIPPED);
            }

            report.setRetryCount(report.getRetryCount() + 1);
            report.setToolError(null);
            reportRepository.save(report);
            log.info("Retry #{} prepared for reportId={}", report.getRetryCount(), reportId);
            return true;
        });

        if (Boolean.TRUE.equals(prepared)) {
            handleAsync(reportId);
            return true;
        }
        return false;
    }

    /**
     * 同步执行工具链（供直接调用场景）。
     *
     * <p>Excel 和邮件在同一个 @Transactional 内完成，保留原有语义。</p>
     */
    @Transactional
    public void handle(Long reportId) {
        handleInTransaction(reportId);
    }

    // ---- 事务内阶段 ----

    /**
     * 同步路径：在调用方事务内执行 Excel + 邮件。
     */
    private void handleInTransaction(Long reportId) {
        boolean shouldSendEmail = handleExcelPhase(reportId);
        if (shouldSendEmail) {
            PsychologicalReport managedReport = reportRepository.findById(reportId)
                    .orElseThrow();
            sendAlerts(managedReport);
            reportRepository.save(managedReport);
        }
    }

    /**
     * Excel 写入阶段（幂等）。
     *
     * @return {@code true} 如果应该继续进入邮件阶段
     */
    private boolean handleExcelPhase(Long reportId) {
        PsychologicalReport managedReport = reportRepository.findById(reportId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Report not found: " + reportId));

        if (managedReport.getExcelStatus() != ToolStatus.PENDING) {
            log.info("Tool chain already executed for reportId={}, excelStatus={}",
                    reportId, managedReport.getExcelStatus());
            // 如果 Excel 已经成功且风险等级为 HIGH，仍然返回 true，
            // 让邮件阶段有机会补发（处理上次崩溃在 Excel 后、邮件前的情况）。
            return managedReport.getExcelStatus() == ToolStatus.SUCCESS
                    && managedReport.getRiskLevel() == RiskLevel.HIGH;
        }

        writeExcel(managedReport);
        reportRepository.save(managedReport);
        return managedReport.getRiskLevel() == RiskLevel.HIGH
                && managedReport.getExcelStatus() == ToolStatus.SUCCESS;
    }

    private void writeExcel(PsychologicalReport report) {
        try {
            excelReportWriter.write(report);
            report.setExcelStatus(ToolStatus.SUCCESS);
        } catch (Exception exception) {
            report.setExcelStatus(ToolStatus.FAILED);
            report.setToolError(shorten(exception.getMessage()));
        }
    }

    /**
     * 同步路径的邮件发送（在调用方事务内执行 SMTP）。
     */
    private void sendAlerts(PsychologicalReport report) {
        boolean allSuccess = true;
        for (String recipient : properties.getMcp().getEmail().getRecipients()) {
            AlertRecord alertRecord = new AlertRecord();
            alertRecord.setReport(report);
            alertRecord.setRecipient(recipient);
            alertRecordRepository.save(alertRecord);

            boolean sent = false;
            int maxAttempts = Math.max(1, properties.getMcp().getEmail().getMaxRetries() + 1);
            for (int attempt = 0; attempt < maxAttempts && !sent; attempt++) {
                try {
                    alertRecord.incrementAttempts();
                    alertNotifier.notify(alertRecord, report);
                    alertRecord.setStatus(ToolStatus.SUCCESS);
                    sent = true;
                } catch (Exception exception) {
                    alertRecord.setStatus(ToolStatus.FAILED);
                    alertRecord.setErrorMessage(shorten(exception.getMessage()));
                }
            }
            alertRecordRepository.save(alertRecord);
            allSuccess = allSuccess && sent;
        }
        report.setEmailStatus(allSuccess ? ToolStatus.SUCCESS : ToolStatus.FAILED);
    }

    // ---- 事务外邮件阶段（异步路径专用） ----

    /**
     * 异步路径：邮件在 DB 事务外发送。
     *
     * <p>每个收件人：先创建预警记录并提交事务 → 发送 SMTP → 更新发送结果。</p>
     */
    private void doEmailPhase(Long reportId) {
        PsychologicalReport report = reportRepository.findById(reportId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Report not found: " + reportId));

        if (report.getRiskLevel() != RiskLevel.HIGH) {
            return;
        }
        if (report.getEmailStatus() != ToolStatus.SKIPPED
                && report.getEmailStatus() != ToolStatus.PENDING) {
            log.info("Email already processed for reportId={}, emailStatus={}",
                    reportId, report.getEmailStatus());
            return;
        }

        boolean allSuccess = true;
        for (String recipient : properties.getMcp().getEmail().getRecipients()) {
            boolean sent = trySendEmail(report, recipient);
            allSuccess = allSuccess && sent;
        }

        boolean finalAllSuccess = allSuccess;
        transactionTemplate.executeWithoutResult(status -> {
            PsychologicalReport r = reportRepository.findById(reportId)
                    .orElseThrow();
            r.setEmailStatus(finalAllSuccess ? ToolStatus.SUCCESS : ToolStatus.FAILED);
            reportRepository.save(r);
        });
    }

    /**
     * 向单个收件人发送预警。
     *
     * <p>1. 在事务内创建 AlertRecord 并提交<br>
     * 2. 在事务外发送 SMTP（含重试）<br>
     * 3. 在事务内更新发送结果</p>
     *
     * @param report 报告实体（可能是游离态，只读使用）
     * @param recipient 收件人地址
     * @return 是否发送成功
     */
    private boolean trySendEmail(PsychologicalReport report, String recipient) {
        AlertRecord alertRecord = transactionTemplate.execute(status -> {
            PsychologicalReport ref = reportRepository.getReferenceById(report.getId());
            AlertRecord ar = new AlertRecord();
            ar.setReport(ref);
            ar.setRecipient(recipient);
            return alertRecordRepository.save(ar);
        });

        if (alertRecord == null) {
            return false;
        }

        boolean sent = false;
        int maxAttempts = Math.max(1,
                properties.getMcp().getEmail().getMaxRetries() + 1);
        for (int attempt = 0; attempt < maxAttempts && !sent; attempt++) {
            try {
                alertRecord.incrementAttempts();
                alertNotifier.notify(alertRecord, report);
                alertRecord.setStatus(ToolStatus.SUCCESS);
                sent = true;
            } catch (Exception exception) {
                alertRecord.setStatus(ToolStatus.FAILED);
                alertRecord.setErrorMessage(shorten(exception.getMessage()));
            }
        }

        boolean finalSent = sent;
        transactionTemplate.executeWithoutResult(status ->
                alertRecordRepository.save(alertRecord));
        return finalSent;
    }

    // ---- 失败兜底写入 ----

    /**
     * 在独立事务中写入工具链执行失败状态。
     *
     * <p>当主事务自身失败（如 DB 连接断开）时调用，
     * 确保报告不会永远停留在 PENDING 状态。</p>
     */
    private void persistErrorInNewTransaction(Long reportId, String errorMessage) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                PsychologicalReport report = reportRepository.findById(reportId)
                        .orElse(null);
                if (report != null) {
                    report.setExcelStatus(ToolStatus.FAILED);
                    report.setToolError(shorten(errorMessage));
                    reportRepository.save(report);
                }
            });
        } catch (Exception ex) {
            log.error("Failed to persist tool error for reportId={}", reportId, ex);
        }
    }

    /**
     * 在独立事务中更新邮件发送失败状态。
     */
    private void updateEmailStatusFallback(Long reportId, ToolStatus status,
                                           String errorMessage) {
        try {
            transactionTemplate.executeWithoutResult(statusCb -> {
                PsychologicalReport report = reportRepository.findById(reportId)
                        .orElse(null);
                if (report != null) {
                    report.setEmailStatus(status);
                    report.setToolError(shorten(errorMessage));
                    reportRepository.save(report);
                }
            });
        } catch (Exception ex) {
            log.error("Failed to update email status for reportId={}", reportId, ex);
        }
    }

    private String shorten(String message) {
        if (message == null) {
            return "";
        }
        return message.length() > 500 ? message.substring(0, 500) : message;
    }
}
