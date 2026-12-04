package ru.vk.itmo.scheduler.slotwise.domain.reschedule;

import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.BusyRules;
import ru.vk.itmo.scheduler.slotwise.domain.CommissionCandidate;
import ru.vk.itmo.scheduler.slotwise.domain.Dependency;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Person;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Room;
import ru.vk.itmo.scheduler.slotwise.domain.SlotRange;
import ru.vk.itmo.scheduler.slotwise.domain.TimeGrid;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Finds every (start slot, room) pair where one event satisfies all hard constraints (H1–H8, H10)
 * while all other assignments remain fixed (UX-13, drag-and-drop).
 */
public final class PlacementCandidates {

    public record Candidate(int start, long roomId) {
    }

    private record FixedPlacement(Event event, SlotRange range, int day, Long physicalRoom) {
    }

    private PlacementCandidates() {
    }

    /**
     * Lists distinct feasible placements sorted by start slot, then room id.
     *
     * <p>If {@code existingAssignment} has a non-empty commission, that exact commission is kept;
     * otherwise a pair is eligible whenever the session pool has enough free candidates (and a chair
     * if required) for the event's commission requirement.
     */
    public static List<Candidate> find(Problem problem, List<Assignment> otherAssignments,
                                       long eventId, Assignment existingAssignment) {
        Map<Long, Event> events = problem.events().stream().collect(Collectors.toMap(Event::id, Function.identity()));
        Event event = events.get(eventId);
        if (event == null) {
            return List.of();
        }
        TimeGrid grid = problem.grid();
        Map<Long, Room> rooms = problem.rooms().stream().collect(Collectors.toMap(Room::id, Function.identity()));
        Map<Long, Person> people = problem.people().stream().collect(Collectors.toMap(Person::id, Function.identity()));
        Map<Long, CommissionCandidate> pool = problem.commissionPool().stream()
                .collect(Collectors.toMap(CommissionCandidate::personId, Function.identity()));

        List<Room> matchingRooms = matchingRooms(problem, event);
        if (matchingRooms.isEmpty()) {
            return List.of();
        }

        // Reuse the event's existing commission if present; if it already violates H6, no slot can fix it.
        List<Long> fixedCommission = null;
        List<CommissionCandidate> poolCandidates = List.of();
        if (event.commission().size() > 0) {
            if (existingAssignment != null && !existingAssignment.commission().isEmpty()) {
                if (!validCommission(event, existingAssignment, pool)) {
                    return List.of();
                }
                fixedCommission = existingAssignment.commission();
            } else {
                poolCandidates = eligibleCandidates(problem, event);
                if (poolCandidates.size() < event.commission().size()
                        || event.commission().chairRequired()
                        && poolCandidates.stream().noneMatch(CommissionCandidate::canChair)) {
                    return List.of();
                }
            }
        }

        Map<Long, FixedPlacement> fixedByEvent = new HashMap<>();
        Map<Long, BitSet> roomBusy = new HashMap<>();
        Map<Long, BitSet> personBusy = new HashMap<>();
        Map<Long, List<FixedPlacement>> personOnsite = new HashMap<>();
        Map<Long, List<FixedPlacement>> studentPrep = new HashMap<>();

        for (Room room : matchingRooms) {
            if (!room.online()) {
                BitSet busy = new BitSet(grid.slotCount());
                room.busy().forEach(range -> busy.set(range.start(), range.end()));
                roomBusy.put(room.id(), busy);
            }
        }
        Set<Long> relevantPeople = new HashSet<>(event.participants());
        if (fixedCommission != null) {
            relevantPeople.addAll(fixedCommission);
        } else {
            poolCandidates.forEach(c -> relevantPeople.add(c.personId()));
        }
        for (long personId : relevantPeople) {
            Person person = people.get(personId);
            if (person == null) {
                continue;
            }
            BitSet busy = new BitSet(grid.slotCount());
            for (Person.Busy interval : person.busy()) {
                if (BusyRules.isHard(person.role(), interval.kind(), event.scope())) {
                    busy.set(interval.range().start(), interval.range().end());
                }
            }
            personBusy.put(personId, busy);
        }

        for (Assignment other : otherAssignments) {
            if (other.eventId() == eventId) {
                continue;
            }
            Event otherEvent = events.get(other.eventId());
            if (otherEvent == null || (long) other.start() + otherEvent.duration() > grid.slotCount()) {
                continue;
            }
            SlotRange range = SlotRange.ofLength(other.start(), otherEvent.duration());
            Room room = rooms.get(other.roomId());
            Long physicalRoom = room != null && !room.online() ? room.id() : null;
            FixedPlacement placement = new FixedPlacement(otherEvent, range, grid.dayOf(range.start()), physicalRoom);
            fixedByEvent.put(otherEvent.id(), placement);

            if (physicalRoom != null) {
                BitSet occupied = roomBusy.get(physicalRoom);
                if (occupied != null) {
                    occupied.set(range.start(), range.end());
                }
            }
            Set<Long> attendees = new HashSet<>(otherEvent.participants());
            attendees.addAll(other.commission());
            for (long personId : attendees) {
                if (!relevantPeople.contains(personId)) {
                    continue;
                }
                BitSet occupied = personBusy.get(personId);
                if (occupied != null) {
                    occupied.set(range.start(), range.end());
                }
                if (physicalRoom != null) {
                    personOnsite.computeIfAbsent(personId, _ -> new ArrayList<>()).add(placement);
                }
                Person person = people.get(personId);
                if (person != null && person.role() == Person.Role.STUDENT && otherEvent.preparationDays() > 0) {
                    studentPrep.computeIfAbsent(personId, _ -> new ArrayList<>()).add(placement);
                }
            }
        }

        List<Dependency> dependencies = problem.dependencies().stream()
                .filter(d -> (d.before() == eventId && fixedByEvent.containsKey(d.after()))
                        || (d.after() == eventId && fixedByEvent.containsKey(d.before())))
                .toList();
        List<Long> requiredPeople = new ArrayList<>(event.participants());
        if (fixedCommission != null) {
            requiredPeople.addAll(fixedCommission);
        }
        List<Long> students = event.preparationDays() > 0
                ? event.participants().stream().filter(id -> people.get(id).role() == Person.Role.STUDENT).toList()
                : List.of();

        int duration = event.duration();
        int buffer = problem.roomChangeBuffer();
        List<Candidate> result = new ArrayList<>();

        for (SlotRange period : grid.workingPeriods()) {
            int lastStart = period.end() - duration;
            for (int start = period.start(); start <= lastStart; start++) {
                int end = start + duration;
                int day = grid.dayOf(start);
                if (!fitsDependencies(eventId, start, end, day, dependencies, fixedByEvent)
                        || !fitsPreparation(event.preparationDays(), day, students, studentPrep)
                        || !allFree(requiredPeople, personBusy, start, end)) {
                    continue;
                }
                for (Room room : matchingRooms) {
                    if (!room.online() && overlaps(roomBusy.get(room.id()), start, end)) {
                        continue;
                    }
                    Long physicalRoom = room.online() ? null : room.id();
                    if (physicalRoom != null && !allBufferOk(requiredPeople, personOnsite, start, end, physicalRoom, buffer)) {
                        continue;
                    }
                    if (fixedCommission == null && event.commission().size() > 0
                            && !hasFeasibleCommission(poolCandidates, event.commission(), personBusy, personOnsite,
                            start, end, physicalRoom, buffer)) {
                        continue;
                    }
                    result.add(new Candidate(start, room.id()));
                }
            }
        }
        return List.copyOf(result);
    }

    private static List<Room> matchingRooms(Problem problem, Event event) {
        int neededSeats = event.participants().size() + event.commission().size();
        boolean online = event.format() == Event.Format.ONLINE;
        return problem.rooms().stream()
                .filter(room -> room.online() == online
                        && (online || (room.capacity() >= neededSeats && room.equipment().containsAll(event.equipment()))))
                .toList();
    }

    private static boolean validCommission(Event event, Assignment existing, Map<Long, CommissionCandidate> pool) {
        List<Long> members = existing.commission();
        if (members.size() != event.commission().size()) {
            return false;
        }
        for (long member : members) {
            if (!pool.containsKey(member) || event.participants().contains(member)
                    || event.commissionExcluded().contains(member)) {
                return false;
            }
        }
        OptionalLong chair = existing.chair();
        if (chair.isPresent()) {
            CommissionCandidate candidate = pool.get(chair.getAsLong());
            return candidate != null && candidate.canChair();
        }
        return !event.commission().chairRequired();
    }

    private static List<CommissionCandidate> eligibleCandidates(Problem problem, Event event) {
        Set<Long> excluded = new HashSet<>(event.participants());
        excluded.addAll(event.commissionExcluded());
        return problem.commissionPool().stream().filter(c -> !excluded.contains(c.personId())).toList();
    }

    private static boolean fitsDependencies(long eventId, int start, int end, int day,
                                            List<Dependency> dependencies, Map<Long, FixedPlacement> fixed) {
        for (Dependency dep : dependencies) {
            if (dep.before() == eventId) {
                FixedPlacement after = fixed.get(dep.after());
                int days = after.day() - day;
                if (end > after.range().start() || days < dep.minGapDays()
                        || (dep.maxGapDays().isPresent() && days > dep.maxGapDays().getAsInt())) {
                    return false;
                }
            } else {
                FixedPlacement before = fixed.get(dep.before());
                int days = day - before.day();
                if (before.range().end() > start || days < dep.minGapDays()
                        || (dep.maxGapDays().isPresent() && days > dep.maxGapDays().getAsInt())) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean fitsPreparation(int eventPrepDays, int day, List<Long> students,
                                           Map<Long, List<FixedPlacement>> studentPrep) {
        for (long studentId : students) {
            for (FixedPlacement other : studentPrep.getOrDefault(studentId, List.of())) {
                int needed = Math.max(eventPrepDays, other.event().preparationDays());
                if (Math.abs(day - other.day()) < needed) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean allFree(List<Long> people, Map<Long, BitSet> personBusy, int start, int end) {
        for (long personId : people) {
            if (overlaps(personBusy.get(personId), start, end)) {
                return false;
            }
        }
        return true;
    }

    private static boolean allBufferOk(List<Long> people, Map<Long, List<FixedPlacement>> personOnsite,
                                       int start, int end, long physicalRoom, int buffer) {
        if (buffer == 0) {
            return true;
        }
        for (long personId : people) {
            if (!bufferOk(personOnsite.get(personId), start, end, physicalRoom, buffer)) {
                return false;
            }
        }
        return true;
    }

    private static boolean bufferOk(List<FixedPlacement> onsite, int start, int end, long physicalRoom, int buffer) {
        if (onsite == null || buffer == 0) {
            return true;
        }
        for (FixedPlacement other : onsite) {
            if (other.physicalRoom() == physicalRoom) {
                continue;
            }
            if (other.range().end() <= start && start - other.range().end() < buffer) {
                return false;
            }
            if (end <= other.range().start() && other.range().start() - end < buffer) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasFeasibleCommission(List<CommissionCandidate> candidates,
                                                 Event.CommissionRequirement requirement,
                                                 Map<Long, BitSet> personBusy,
                                                 Map<Long, List<FixedPlacement>> personOnsite,
                                                 int start, int end, Long physicalRoom, int buffer) {
        int available = 0;
        boolean hasChair = !requirement.chairRequired();
        for (CommissionCandidate candidate : candidates) {
            long id = candidate.personId();
            if (overlaps(personBusy.get(id), start, end)) {
                continue;
            }
            if (physicalRoom != null && !bufferOk(personOnsite.get(id), start, end, physicalRoom, buffer)) {
                continue;
            }
            available++;
            hasChair |= candidate.canChair();
            if (available >= requirement.size() && hasChair) {
                return true;
            }
        }
        return false;
    }

    private static boolean overlaps(BitSet busy, int start, int end) {
        int next = busy.nextSetBit(start);
        return next >= 0 && next < end;
    }
}
