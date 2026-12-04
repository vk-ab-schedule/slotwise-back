package ru.vk.itmo.scheduler.slotwise.solving.api.dto;

import ru.vk.itmo.scheduler.slotwise.common.api.ApiIssue;

import java.util.List;

public record RescheduleAffectedResponse(
        long variantId,
        long sessionId,
        long inputVersion,
        List<Long> affectedEventIds,
        List<Long> pinnedEventIds,
        List<ApiIssue> issues,
        List<ApiIssue> lockedConflicts) {
}
