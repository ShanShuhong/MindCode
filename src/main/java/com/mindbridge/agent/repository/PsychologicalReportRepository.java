package com.mindbridge.agent.repository;

import com.mindbridge.agent.domain.PsychologicalReport;
import com.mindbridge.agent.domain.ToolStatus;
import java.util.List;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 心理报告的数据访问接口。
 */
public interface PsychologicalReportRepository extends JpaRepository<PsychologicalReport, Long> {

    /** 当前用户自己的报告查询，主要保留给接口扩展。 */
    @EntityGraph(attributePaths = {"user", "session"})
    List<PsychologicalReport> findTop50ByUser_IdOrderByCreatedAtDesc(Long userId);

    /** 管理员后台报告列表。 */
    @EntityGraph(attributePaths = {"user", "session"})
    List<PsychologicalReport> findTop100ByOrderByCreatedAtDesc();

    /** Excel 写入记录页面只需要写入成功的报告。 */
    @EntityGraph(attributePaths = {"user", "session"})
    List<PsychologicalReport> findTop100ByExcelStatusOrderByCreatedAtDesc(ToolStatus excelStatus);

    /**
     * 查找所有处于指定 Excel 状态的报告。
     * 启动补偿扫描用它找出重启后遗留在 PENDING 状态的报告。
     */
    List<PsychologicalReport> findByExcelStatus(ToolStatus excelStatus);

    /**
     * 查找指定 Excel 状态且创建时间早于给定时间的报告。
     * 定时重试用它找出长时间卡在 PENDING 状态的报告，避免与正常执行竞态。
     */
    List<PsychologicalReport> findByExcelStatusAndCreatedAtBefore(ToolStatus excelStatus, java.time.Instant createdBefore);

    /**
     * 查找指定 Excel 状态且重试次数未达上限的报告。
     * 定时重试用它找出 FAILED 但仍可重试的报告。
     */
    List<PsychologicalReport> findByExcelStatusAndRetryCountLessThan(ToolStatus excelStatus, int maxRetries);
}
