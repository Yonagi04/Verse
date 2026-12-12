package com.yonagi.verse.modules.tenant.service;

/** 动态操作人的最小安全快照。 */
public record ActorSnapshot(Long userId, String username, String nickname) {}
