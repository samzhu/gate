package io.github.samzhu.gate.service;

/**
 * 一次輪替選出的上游金鑰與別名。
 *
 * @param key 限寫入上游請求標頭的憑證，不可記錄整個物件
 * @param alias 可供日誌和用量事件使用的別名
 */
public record ApiKeySelection(
    String key,
    String alias
) {}
