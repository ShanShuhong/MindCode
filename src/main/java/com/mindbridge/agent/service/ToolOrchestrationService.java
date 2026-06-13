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
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@Service
/**
 * 后台工具编排服务。
 *
 * <p>心理报告生成后，按"写 Excel → 高风险发预警"的顺序执行工具链。
 * 采用三层防线保证异步并发安全：状态门控、幂等性保护、惰性执行 + 超时。</p>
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
     * 异步执行工具链。
     *
     * <p>使用 Mono 惰性执行：任务排队期间报告状态可能已变化，
     * 真正执行时才从数据库读取最新状态并验证。</p>
     */
    public void handleAsync(Long reportId) {
        Mono.fromRunnable(() ->
                transactionTemplate.executeWithoutResult(
                        status -> handleInTransaction(reportId)))
                .subscribeOn(Schedulers.fromExecutor(mcpTaskExecutor))
                .timeout(Duration.ofSeconds(30))
                .doOnError(error -> log.error("工具链执行失败 reportId={}", reportId, error))
                .onErrorComplete()
                .subscribe();
    }

    @Transactional
    public void handle(Long reportId) {
        handleInTransaction(reportId);
    }

    private void handleInTransaction(Long reportId) {
        PsychologicalReport report = reportRepository.findById(reportId)
                .orElseThrow(() -> new IllegalArgumentException("Report not found: " + reportId));

        // ============================================
        // 第一道防线：状态门控 —— 风险判定未完成则拒绝执行
        // ============================================
        if (report.getAssessmentStatus() != ToolStatus.SUCCESS) {
            log.warn("报告 {} 风险判定尚未完成（assessmentStatus={}），跳过工具链执行",
                    reportId, report.getAssessmentStatus());
            return;
        }

        // ============================================
        // 第二道防线：幂等性保护 —— Excel 已写入则跳过，但不跳过未完成的邮件
        // ============================================
        if (report.getExcelStatus() == ToolStatus.SUCCESS) {
            log.info("报告 {} Excel 已写入，跳过重复写入", reportId);
            // Excel 已写但高风险邮件未发 → 补发邮件
            if (report.getRiskLevel() == RiskLevel.HIGH
                    && report.getEmailStatus() != ToolStatus.SUCCESS) {
                log.info("报告 {} 补发高风险预警邮件", reportId);
                sendAlerts(report);
                reportRepository.save(report);
            }
            return;
        }

        // 正常路径：写 Excel → 高风险发邮件
        writeExcel(report);
        if (report.getRiskLevel() == RiskLevel.HIGH
                && report.getExcelStatus() == ToolStatus.SUCCESS) {
            sendAlerts(report);
        }
        reportRepository.save(report);
    }

    private void writeExcel(PsychologicalReport report) {
        try {
            excelReportWriter.write(report);
            report.setExcelStatus(ToolStatus.SUCCESS);
            report.setToolError(null);
        } catch (Exception exception) {
            report.setExcelStatus(ToolStatus.FAILED);
            report.setToolError(shorten(exception.getMessage()));
            log.error("Excel 写入失败 reportId={}", report.getId(), exception);
        }
    }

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
                    log.error("邮件预警失败 reportId={} recipient={} attempt={}",
                            report.getId(), recipient, attempt + 1, exception);
                }
            }
            alertRecordRepository.save(alertRecord);
            allSuccess = allSuccess && sent;
        }
        report.setEmailStatus(allSuccess ? ToolStatus.SUCCESS : ToolStatus.FAILED);
    }

    private String shorten(String message) {
        if (message == null) {
            return "";
        }
        return message.length() > 500 ? message.substring(0, 500) : message;
    }
}
