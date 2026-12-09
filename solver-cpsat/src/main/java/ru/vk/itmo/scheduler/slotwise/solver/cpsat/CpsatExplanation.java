package ru.vk.itmo.scheduler.slotwise.solver.cpsat;

import com.google.ortools.Loader;
import com.google.ortools.sat.CpSolver;
import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.BusyRules;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Person;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Room;
import ru.vk.itmo.scheduler.slotwise.domain.SlotRange;
import ru.vk.itmo.scheduler.slotwise.domain.validation.ScheduleValidator;
import ru.vk.itmo.scheduler.slotwise.solver.cpsat.exception.BudgetExhaustedException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Checks a single omitted event with all other assignments fixed to the selected variant. */
public final class CpsatExplanation {
    public enum Status {
        PLACEABLE, SUGGESTION_FOUND, NO_SUGGESTION, BUDGET_EXHAUSTED
    }

    public enum Change {
        ADD_ROOM_EQUIPMENT, PROVIDE_LARGER_ROOM, REVIEW_CRITICAL_BUSY_TIME
    }

    public record Suggestion(Change change, long subjectId, Optional<SlotRange> affectedRange, Assignment placement) {
    }

    public record Result(Status status, Optional<Suggestion> suggestion) {
        private Result(Status status) {
            this(status, Optional.empty());
        }
    }

    private record Trial(Change change, long subjectId, Optional<SlotRange> affectedRange, Supplier<Problem> input) {
    }

    private CpsatExplanation() {
    }

    public static Result explain(Problem problem, List<Assignment> fixed, long eventId, Duration budget) {
        long started = System.nanoTime();
        long budgetNanos = budget.toNanos();
        long deadline = started + budgetNanos;
        try {
            remaining(deadline);
            Loader.loadNativeLibraries();
            var target = problem.event(eventId);
            var input = restrictToFixedAssignments(problem, fixed, target);
            if (placement(input, target.id(), deadline).isPresent()) {
                return new Result(Status.PLACEABLE);
            }
            for (var trial : trials(input, target)) {
                remaining(deadline);
                var confirmed = placement(trial.input().get(), eventId, deadline);
                if (confirmed.isPresent()) {
                    var suggestion = new Suggestion(trial.change(), trial.subjectId(), trial.affectedRange(), confirmed.get());
                    return new Result(Status.SUGGESTION_FOUND, Optional.of(suggestion));
                }
            }
            return new Result(Status.NO_SUGGESTION);
        } catch (BudgetExhaustedException exhausted) {
            return new Result(Status.BUDGET_EXHAUSTED);
        }
    }

    private static Problem restrictToFixedAssignments(Problem problem, List<Assignment> fixed, Event target) {
        var pins = fixed.stream().filter(assignment -> assignment.eventId() != target.id()).toList();
        var eventIds = new HashSet<Long>();
        eventIds.add(target.id());
        pins.forEach(assignment -> eventIds.add(assignment.eventId()));
        return problem.toBuilder().clearEvents()
                .events(problem.events().stream().filter(event -> eventIds.contains(event.id())).toList())
                .clearDependencies().dependencies(problem.dependencies().stream()
                        .filter(dependency -> eventIds.contains(dependency.before()) && eventIds.contains(dependency.after()))
                        .toList())
                .clearPinned().pinned(pins).clearBaseline().build();
    }

    private static Optional<Assignment> placement(Problem input, long eventId, long deadline) {
        remaining(deadline);
        var model = new CpsatModel(input, () -> remaining(deadline));
        model.model.addEquality(model.events.get(eventId).assigned, 1);
        var solver = new CpSolver();
        solver.getParameters().setNumWorkers(1).setCpModelProbingLevel(0)
                .setMaxTimeInSeconds(remaining(deadline) / (double) TimeUnit.SECONDS.toNanos(1));
        return switch (solver.solve(model.model)) {
            case OPTIMAL, FEASIBLE -> {
                var assignments = model.assignments(solver::value);
                if (!ScheduleValidator.validate(input, assignments).feasible()) {
                    throw new IllegalStateException("CP-SAT returned an invalid diagnostic placement");
                }
                yield assignments.stream().filter(assignment -> assignment.eventId() == eventId).findFirst();
            }
            case INFEASIBLE -> Optional.empty();
            case UNKNOWN -> throw new BudgetExhaustedException("The diagnostic search did not finish within its budget");
            default -> throw new IllegalStateException("Invalid CP-SAT diagnostic model: " + solver.solutionInfo());
        };
    }

    private static List<Trial> trials(Problem input, Event target) {
        var trials = new ArrayList<Trial>();
        int seats = Math.addExact(target.participants().size(), target.commission().size());
        if (target.format() != Event.Format.ONLINE) {
            for (var room : input.rooms()) {
                if (room.online()) {
                    continue;
                }
                if (!room.equipment().containsAll(target.equipment())) {
                    var equipment = new HashSet<>(room.equipment());
                    equipment.addAll(target.equipment());
                    var equipped = new Room(room.id(), room.capacity(), List.copyOf(equipment), room.busy());
                    trials.add(new Trial(Change.ADD_ROOM_EQUIPMENT, room.id(), Optional.empty(),
                            () -> replaceRoom(input, equipped)));
                }
                if (room.capacity() < seats) {
                    var larger = new Room(room.id(), seats, room.equipment(), room.busy());
                    trials.add(new Trial(Change.PROVIDE_LARGER_ROOM, room.id(), Optional.empty(),
                            () -> replaceRoom(input, larger)));
                }
            }
        }
        for (long personId : target.participants()) {
            var person = input.person(personId);
            for (var busy : person.busy()) {
                if (busy.kind() == Person.Busy.Kind.CRITICAL && BusyRules.isHard(person.role(), busy.kind(), target.scope())) {
                    trials.add(new Trial(Change.REVIEW_CRITICAL_BUSY_TIME, personId, Optional.of(busy.range()),
                            () -> freePersonalTime(input, person, busy)));
                }
            }
        }
        return trials;
    }

    private static Problem replaceRoom(Problem input, Room updated) {
        return input.toBuilder().clearRooms().rooms(input.rooms().stream()
                .map(room -> room.id() == updated.id() ? updated : room).toList()).build();
    }

    private static Problem freePersonalTime(Problem input, Person person, Person.Busy interval) {
        var busy = person.busy().stream().filter(existing -> !existing.equals(interval)).toList();
        var available = new Person(person.id(), person.role(), busy);
        return input.toBuilder().clearPeople().people(input.people().stream()
                .map(existing -> existing.id() == person.id() ? available : existing).toList()).build();
    }

    private static long remaining(long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0 || Thread.currentThread().isInterrupted()) {
            throw new BudgetExhaustedException("The diagnostic time budget was exhausted");
        }
        return remaining;
    }
}
