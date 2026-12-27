(function (root, factory) {
  const api = factory();
  if (typeof module === "object" && module.exports) module.exports = api;
  if (root) root.HaloAiPersonalData = api;
})(typeof globalThis !== "undefined" ? globalThis : this, function () {
  "use strict";

  function resourceLabel(resource) {
    const labels = {
      sessions: "会话",
      jobs: "Job",
      usage: "用量记录",
      auditLogs: "审计日志",
      unverified: "历史数据核验",
      personalStore: "个人设置与缓存",
    };
    return labels[resource] || resource || "未知资源";
  }

  const EXPORT_LIMITS = "日志和 Job 各最多导出 10,000 条，附件仅包含引用。";
  function exportNotice(data) {
    const warnings = [];
    if (data.logsTruncated) warnings.push(`日志仅导出 ${data.logsLimit || 10000} 条`);
    if (data.jobsTruncated) warnings.push(`Job 仅导出 ${data.jobsLimit || 10000} 条`);
    if (data.unverifiedResources?.length) warnings.push("已跳过归属未核验的历史记录");
    if (warnings.length || data.partialExport) {
      return `仅导出部分数据。${warnings.join("。") || "部分记录未导出"}。附件仅包含引用，请联系管理员获取其余记录。`;
    }
    return `导出完成。${EXPORT_LIMITS}`;
  }

  function deletionResult(data) {
    if (!data || !Array.isArray(data.failures)) {
      return { complete: false, message: "无法确认删除结果，已保留本地缓存。请刷新并核对个人数据。" };
    }
    const audit = data.auditLogsRetained === true
      ? "管理员策略要求保留审计日志。"
      : data.auditLogsRetained === false
        ? `已删除 ${data.auditLogsDeleted ?? 0} 条审计日志。`
        : "请联系管理员确认审计日志的保留情况。";
    const counts = [
      ["会话", data.sessionsDeleted], ["Job", data.jobsDeleted],
      ["用量记录", data.usageRecordsDeleted], ["图片缓存", data.imageCachesDeleted],
      ["个人设置", data.settingsDeleted],
    ].filter(([, count]) => Number.isInteger(count))
      .map(([label, count]) => `${label} ${count} 条`).join("、");
    const notice = (counts ? "已删除" + counts + "。" : "") + audit + "Halo 附件仍保留，请前往附件管理单独删除。";
    const failedSteps = Array.isArray(data.steps) ? data.steps.filter((step) => step.success === false) : [];
    const failures = data.failures.length ? data.failures : failedSteps;
    if (data.success === true && !data.partialFailure && !failures.length) {
      return { complete: true, message: "个人数据删除完成。" + notice };
    }
    const details = failures.map((item) => `${resourceLabel(item.resource)}：${item.error || "删除失败"}`).join("。");
    return {
      complete: false,
      message: `个人数据未全部删除。${notice}${details || "无法确认所有步骤已成功"}。请核对失败项目后重试。`,
    };
  }

  return { EXPORT_LIMITS, exportNotice, deletionResult };
});
