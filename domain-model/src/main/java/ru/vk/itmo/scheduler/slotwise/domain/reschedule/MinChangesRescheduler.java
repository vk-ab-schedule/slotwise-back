package ru.vk.itmo.scheduler.slotwise.domain.reschedule;

import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.TimeGrid;
import ru.vk.itmo.scheduler.slotwise.domain.validation.Violation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Prepares a minimum-change rescheduling problem (M9, MODEL.md «Перестроение», UX-20):
 * only explicitly locked events stay pinned (H9), while the previous schedule becomes the
 * S5 baseline so any solver minimizes the number of changed events. Optionally freezes
 * unaffected days by pinning assignments on days that have neither affected baseline events
 * nor feasible placement slots for affected events without a prior placement.
 */
public final class MinChangesRescheduler {

    public record Plan(Problem problem,
                       List<Long> affectedEventIds,
                       List<Long> pinnedEventIds,
                       List<Integer> frozenDays,
                       List<Violation> violations,
                       List<Violation> lockedConflicts) {
        public boolean hasLockedConflicts() {
            return !lockedConflicts.isEmpty();
        }
    }

    private MinChangesRescheduler() {
    }

    public static Plan prepare(Problem currentProblem,
                               List<Assignment> baseAssignments,
                               Set<Long> explicitlyLockedEventIds,
                               Set<Long> requestedEventIds,
                               boolean freezeUnaffectedDays) {
        PartialRescheduler.Plan partial = PartialRescheduler.prepare(
                currentProblem, baseAssignments, explicitlyLockedEventIds, requestedEventIds);
        List<Assignment> structuralBase = partial.problem().baseline();
        Set<Long> affected = new HashSet<>(partial.affectedEventIds());
        Set<Long> conflictingLocks = new HashSet<>();
        partial.lockedConflicts().forEach(violation -> conflictingLocks.addAll(violation.eventIds()));

        TimeGrid grid = currentProblem.grid();
        Set<Integer> affectedDays = new HashSet<>();
        Set<Integer> baseDays = new TreeSet<>();
        Set<Long> baselineEventIds = new HashSet<>();
        for (Assignment assignment : structuralBase) {
            baselineEventIds.add(assignment.eventId());
            int day = grid.dayOf(assignment.start());
            baseDays.add(day);
            if (affected.contains(assignment.eventId())) {
                affectedDays.add(day);
            }
        }

        Set<Integer> frozenDays = new TreeSet<>();
        if (freezeUnaffectedDays) {
            for (long eventId : affected) {
                if (!baselineEventIds.contains(eventId)) {
                    for (PlacementCandidates.Candidate candidate
                            : PlacementCandidates.find(currentProblem, List.of(), eventId, null)) {
                        affectedDays.add(grid.dayOf(candidate.start()));
                    }
                }
            }
            for (int day : baseDays) {
                if (!affectedDays.contains(day)) {
                    frozenDays.add(day);
                }
            }
        }

        List<Assignment> pinned = new ArrayList<>();
        for (Assignment assignment : structuralBase) {
            long eventId = assignment.eventId();
            boolean keepExplicitLock = explicitlyLockedEventIds.contains(eventId) && !conflictingLocks.contains(eventId);
            boolean inFrozenDay = freezeUnaffectedDays && frozenDays.contains(grid.dayOf(assignment.start()));
            if (keepExplicitLock || inFrozenDay) {
                pinned.add(assignment);
            }
        }

        Problem rescheduleProblem = partial.problem().toBuilder()
                .clearPinned()
                .pinned(pinned)
                .build();
        List<Long> pinnedIds = pinned.stream().map(Assignment::eventId).toList();
        return new Plan(rescheduleProblem, partial.affectedEventIds(), pinnedIds,
                List.copyOf(frozenDays), partial.violations(), partial.lockedConflicts());
    }
}
