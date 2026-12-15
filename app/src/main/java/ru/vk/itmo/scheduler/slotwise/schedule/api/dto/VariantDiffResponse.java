package ru.vk.itmo.scheduler.slotwise.schedule.api.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import ru.vk.itmo.scheduler.slotwise.eventtype.EventFormat;
import ru.vk.itmo.scheduler.slotwise.schedule.AssignmentStatus;

import java.time.Instant;
import java.util.List;

/**
 * Difference between two variants of the same planning session (M9, UX-20).
 */
public record VariantDiffResponse(
        long variantId,
        long baseVariantId,
        long sessionId,
        @NotNull DiffSummary summary,
        @NotNull List<Long> affectedAccountIds,
        @NotNull List<EventDiff> events) {

    public record DiffSummary(
            int totalEvents,
            int unchangedEvents,
            int movedEvents,
            int newlyAssignedEvents,
            int unassignedEvents,
            int affectedPeopleCount,
            int unassignedDelta,
            long penaltyDelta) {
    }

    public record EventDiff(
            long eventId,
            @NotNull String title,
            @NotNull EventFormat format,
            @NotNull ChangeKind kind,
            @NotNull List<ChangedField> changedFields,
            @NotNull List<Long> affectedAccountIds,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) AssignmentSnapshot before,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) AssignmentSnapshot after) {
    }

    public record AssignmentSnapshot(
            @NotNull AssignmentStatus status,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) Instant startsAt,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) Instant endsAt,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) ScheduleRoomResponse room,
            @NotNull List<ScheduleParticipantResponse> participants,
            @NotNull List<ScheduleCommissionMemberResponse> commissionMembers) {
    }

    public enum ChangeKind {
        MOVED,
        ASSIGNED,
        UNASSIGNED,
        UNCHANGED
    }

    public enum ChangedField {
        TIME,
        ROOM,
        COMMISSION,
        CHAIR,
        PARTICIPANTS
    }
}
