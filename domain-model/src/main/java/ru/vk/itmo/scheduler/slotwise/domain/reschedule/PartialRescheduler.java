package ru.vk.itmo.scheduler.slotwise.domain.reschedule;

import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.CommissionCandidate;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Person;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Room;
import ru.vk.itmo.scheduler.slotwise.domain.validation.ScheduleValidator;
import ru.vk.itmo.scheduler.slotwise.domain.validation.Violation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Prepares a partial rescheduling problem (M7, MODEL.md «Перестроение», UX-20): detects events affected by
 * changed session data, unassigned events and explicitly requested events, then pins all unaffected assignments (H9)
 * so any solver re-places only the affected subset.
 */
public final class PartialRescheduler {

    public record Plan(Problem problem,
                       List<Long> affectedEventIds,
                       List<Long> pinnedEventIds,
                       List<Violation> violations,
                       List<Violation> lockedConflicts) {
        public boolean hasLockedConflicts() {
            return !lockedConflicts.isEmpty();
        }
    }

    private PartialRescheduler() {
    }

    public static Plan prepare(Problem currentProblem,
                               List<Assignment> baseAssignments,
                               Set<Long> explicitlyLockedEventIds,
                               Set<Long> requestedEventIds) {
        Problem unpinned = currentProblem.toBuilder().clearPinned().clearBaseline().build();
        Set<Long> currentEventIds = new HashSet<>();
        currentProblem.events().forEach(event -> currentEventIds.add(event.id()));

        Map<Long, Assignment> baseByEvent = new HashMap<>();
        for (Assignment assignment : baseAssignments) {
            if (currentEventIds.contains(assignment.eventId())) {
                baseByEvent.put(assignment.eventId(), assignment);
            }
        }
        List<Assignment> validBase = baseByEvent.values().stream()
                .sorted(Comparator.comparingLong(Assignment::eventId))
                .toList();

        // Check explicitly locked events on their own: if a lock itself is broken or requested to move,
        // the organizer must unlock it explicitly rather than having the system move it silently (UX-20).
        List<Assignment> lockedAssignments = validBase.stream()
                .filter(assignment -> explicitlyLockedEventIds.contains(assignment.eventId()))
                .toList();
        List<Violation> lockedConflicts = new ArrayList<>();
        if (!lockedAssignments.isEmpty()) {
            lockedConflicts.addAll(ScheduleValidator.validate(unpinned, lockedAssignments).violations());
        }
        for (long requestedId : requestedEventIds) {
            if (explicitlyLockedEventIds.contains(requestedId) && baseByEvent.containsKey(requestedId)) {
                lockedConflicts.add(new Violation(Violation.Reason.PINNED_CHANGED,
                        "Зафиксированное событие нельзя перестроить без снятия фиксации",
                        List.of(requestedId), List.of(), List.of()));
            }
        }

        Set<Long> conflictingLocks = new HashSet<>();
        lockedConflicts.forEach(violation -> conflictingLocks.addAll(violation.eventIds()));

        var baseValidation = ScheduleValidator.validate(unpinned, validBase);
        Set<Long> affected = new TreeSet<>();
        for (Event event : currentProblem.events()) {
            if (!baseByEvent.containsKey(event.id())) {
                affected.add(event.id());
            }
        }
        for (long requestedId : requestedEventIds) {
            if (currentEventIds.contains(requestedId) && !explicitlyLockedEventIds.contains(requestedId)) {
                affected.add(requestedId);
            }
        }
        for (Violation violation : baseValidation.violations()) {
            for (long eventId : violation.eventIds()) {
                if (currentEventIds.contains(eventId)
                        && (!explicitlyLockedEventIds.contains(eventId) || conflictingLocks.contains(eventId))) {
                    affected.add(eventId);
                }
            }
        }

        Set<Long> roomIds = currentProblem.rooms().stream().map(Room::id).collect(Collectors.toSet());
        Set<Long> personIds = currentProblem.people().stream().map(Person::id).collect(Collectors.toSet());
        Set<Long> canChairIds = currentProblem.commissionPool().stream()
                .filter(CommissionCandidate::canChair).map(CommissionCandidate::personId).collect(Collectors.toSet());
        int slotCount = currentProblem.grid().slotCount();

        List<Assignment> structuralBase = validBase.stream()
                .filter(a -> fitsProblem(currentProblem, a, roomIds, personIds, canChairIds, slotCount))
                .toList();
        List<Assignment> pinned = structuralBase.stream()
                .filter(assignment -> !affected.contains(assignment.eventId()))
                .toList();
        List<Long> pinnedIds = pinned.stream().map(Assignment::eventId).toList();

        Problem rescheduleProblem = currentProblem.toBuilder()
                .clearPinned()
                .pinned(pinned)
                .clearBaseline()
                .baseline(structuralBase)
                .build();

        return new Plan(rescheduleProblem, List.copyOf(affected), pinnedIds,
                baseValidation.violations(), List.copyOf(lockedConflicts));
    }

    private static boolean fitsProblem(Problem problem, Assignment assignment, Set<Long> rooms,
                                       Set<Long> people, Set<Long> canChair, int slotCount) {
        return rooms.contains(assignment.roomId())
                && people.containsAll(assignment.commission())
                && (assignment.chair().isEmpty() || canChair.contains(assignment.chair().getAsLong()))
                && (long) assignment.start() + problem.event(assignment.eventId()).duration() <= slotCount;
    }
}
