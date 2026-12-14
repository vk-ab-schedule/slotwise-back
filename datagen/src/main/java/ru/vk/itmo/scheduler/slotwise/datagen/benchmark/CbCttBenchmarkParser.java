package ru.vk.itmo.scheduler.slotwise.datagen.benchmark;

import lombok.NonNull;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Person;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Room;
import ru.vk.itmo.scheduler.slotwise.domain.SlotRange;
import ru.vk.itmo.scheduler.slotwise.domain.TimeGrid;
import ru.vk.itmo.scheduler.slotwise.domain.Weights;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Converts an ITC 2007 Track 3 (Curriculum-Based Course Timetabling, {@code .ctt}) instance
 * into a SlotWise {@link Problem}.
 *
 * <p>Each period is a 60-minute slot inside a daily working window of {@code periodsPerDay} slots.
 * Each course lecture becomes an onsite group event. Room capacity from CB-CTT is enforced as a
 * hard constraint (H5) via capacity-tier equipment tags so no synthetic student padding is needed.
 */
public final class CbCttBenchmarkParser {
    private static final LocalDate FIRST_DAY = LocalDate.of(2026, 6, 1);
    private static final int SLOT_MINUTES = 60;
    private static final int SLOTS_PER_DAY = 24;

    private CbCttBenchmarkParser() {
    }

    public static Problem parse(@NonNull Path path) throws IOException {
        return parse(Files.readString(path, StandardCharsets.UTF_8));
    }

    public static Problem parse(@NonNull String content) {
        int days = 0;
        int periodsPerDay = 0;
        Map<String, CourseSpec> courses = new LinkedHashMap<>();
        List<RoomSpec> rooms = new ArrayList<>();
        Map<String, List<String>> curricula = new LinkedHashMap<>();
        Map<String, Set<Integer>> courseUnavailability = new LinkedHashMap<>();

        String section = "";
        for (String rawLine : content.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if ("END.".equals(line)) {
                break;
            }
            if ("COURSES:".equals(line) || "ROOMS:".equals(line)
                    || "CURRICULA:".equals(line) || "UNAVAILABILITY_CONSTRAINTS:".equals(line)) {
                section = line;
                continue;
            }
            if (section.isEmpty()) {
                if (line.startsWith("Days:")) {
                    days = Integer.parseInt(line.substring("Days:".length()).trim());
                } else if (line.startsWith("Periods_per_day:")) {
                    periodsPerDay = Integer.parseInt(line.substring("Periods_per_day:".length()).trim());
                }
                continue;
            }
            String[] parts = line.split("\\s+");
            switch (section) {
                case "COURSES:" -> {
                    if (parts.length < 5) {
                        throw new IllegalArgumentException("Invalid CB-CTT course line: " + line);
                    }
                    CourseSpec course = new CourseSpec(
                            parts[0], parts[1],
                            Integer.parseInt(parts[2]),
                            Integer.parseInt(parts[4]));
                    courses.put(course.id(), course);
                }
                case "ROOMS:" -> {
                    if (parts.length < 2) {
                        throw new IllegalArgumentException("Invalid CB-CTT room line: " + line);
                    }
                    rooms.add(new RoomSpec(parts[0], Integer.parseInt(parts[1])));
                }
                case "CURRICULA:" -> {
                    if (parts.length < 2) {
                        throw new IllegalArgumentException("Invalid CB-CTT curriculum line: " + line);
                    }
                    int count = Integer.parseInt(parts[1]);
                    List<String> members = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        members.add(parts[2 + i]);
                    }
                    curricula.put(parts[0], members);
                }
                case "UNAVAILABILITY_CONSTRAINTS:" -> {
                    if (parts.length < 3) {
                        throw new IllegalArgumentException("Invalid CB-CTT unavailability line: " + line);
                    }
                    int day = Integer.parseInt(parts[1]);
                    int period = Integer.parseInt(parts[2]);
                    courseUnavailability
                            .computeIfAbsent(parts[0], ignored -> new LinkedHashSet<>())
                            .add(slotOf(day, period));
                }
                default -> throw new IllegalStateException("Unexpected section: " + section);
            }
        }

        if (days <= 0 || periodsPerDay <= 0 || periodsPerDay > SLOTS_PER_DAY) {
            throw new IllegalArgumentException("Invalid CB-CTT grid: days=" + days + ", periodsPerDay=" + periodsPerDay);
        }
        if (courses.isEmpty() || rooms.isEmpty()) {
            throw new IllegalArgumentException("CB-CTT instance must define courses and rooms");
        }

        return buildProblem(days, periodsPerDay, courses, rooms, curricula, courseUnavailability);
    }

    private static Problem buildProblem(
            int days,
            int periodsPerDay,
            Map<String, CourseSpec> courses,
            List<RoomSpec> rooms,
            Map<String, List<String>> curricula,
            Map<String, Set<Integer>> courseUnavailability) {
        int slotCount = (days - 1) * SLOTS_PER_DAY + periodsPerDay;
        List<SlotRange> workingPeriods = new ArrayList<>(days);
        for (int day = 0; day < days; day++) {
            workingPeriods.add(SlotRange.ofLength(day * SLOTS_PER_DAY, periodsPerDay));
        }
        Instant origin = FIRST_DAY.atStartOfDay(ZoneOffset.UTC).toInstant();
        TimeGrid grid = new TimeGrid(origin, ZoneOffset.UTC, SLOT_MINUTES, slotCount, workingPeriods);

        Map<String, List<CourseSpec>> coursesByTeacher = new LinkedHashMap<>();
        for (CourseSpec course : courses.values()) {
            coursesByTeacher.computeIfAbsent(course.teacher(), ignored -> new ArrayList<>()).add(course);
        }

        long nextPersonId = 1;
        List<Person> people = new ArrayList<>();
        Map<String, Long> teacherIds = new LinkedHashMap<>();
        Map<String, Long> courseUnavPersonIds = new LinkedHashMap<>();

        for (var entry : coursesByTeacher.entrySet()) {
            String teacherName = entry.getKey();
            List<CourseSpec> taught = entry.getValue();
            // Shared unavailability across all courses of a teacher goes directly on the teacher;
            // course-specific extra unavailability uses a virtual student participant so other courses stay free.
            Set<Integer> shared = new TreeSet<>(courseUnavailability.getOrDefault(taught.getFirst().id(), Set.of()));
            for (int i = 1; i < taught.size(); i++) {
                shared.retainAll(courseUnavailability.getOrDefault(taught.get(i).id(), Set.of()));
            }
            long teacherId = nextPersonId++;
            teacherIds.put(teacherName, teacherId);
            people.add(new Person(teacherId, Person.Role.TEACHER, toTimetableBusy(shared, slotCount)));

            for (CourseSpec course : taught) {
                Set<Integer> extra = new TreeSet<>(courseUnavailability.getOrDefault(course.id(), Set.of()));
                extra.removeAll(shared);
                if (!extra.isEmpty()) {
                    long blockerId = nextPersonId++;
                    courseUnavPersonIds.put(course.id(), blockerId);
                    people.add(new Person(blockerId, Person.Role.STUDENT, toTimetableBusy(extra, slotCount)));
                }
            }
        }

        Map<String, List<Long>> curriculaByCourse = new LinkedHashMap<>();
        for (List<String> members : curricula.values()) {
            Set<String> validCourses = new LinkedHashSet<>();
            for (String courseId : members) {
                if (courses.containsKey(courseId)) {
                    validCourses.add(courseId);
                }
            }
            if (validCourses.size() < 2) {
                continue;
            }
            long curriculumPersonId = nextPersonId++;
            people.add(new Person(curriculumPersonId, Person.Role.STUDENT, List.of()));
            for (String courseId : validCourses) {
                curriculaByCourse.computeIfAbsent(courseId, ignored -> new ArrayList<>()).add(curriculumPersonId);
            }
        }

        List<Integer> capacityTiers = rooms.stream()
                .map(RoomSpec::capacity)
                .distinct()
                .sorted()
                .toList();
        long impossibleTier = capacityTiers.size() + 1L;

        int maxParticipants = 1;
        List<Event> events = new ArrayList<>();
        long nextEventId = 1;
        for (CourseSpec course : courses.values()) {
            List<Long> participants = new ArrayList<>();
            participants.add(teacherIds.get(course.teacher()));
            participants.addAll(curriculaByCourse.getOrDefault(course.id(), List.of()));
            Long courseBlocker = courseUnavPersonIds.get(course.id());
            if (courseBlocker != null) {
                participants.add(courseBlocker);
            }
            maxParticipants = Math.max(maxParticipants, participants.size());

            long requiredTier = requiredCapacityTier(course.students(), capacityTiers, impossibleTier);
            List<Long> equipment = List.of(requiredTier);
            for (int lecture = 0; lecture < course.lectures(); lecture++) {
                events.add(new Event(
                        nextEventId++,
                        1,
                        Event.Scope.GROUP,
                        Event.Format.ONSITE,
                        participants,
                        Event.CommissionRequirement.NONE,
                        List.of(),
                        equipment,
                        0));
            }
        }

        List<Room> domainRooms = new ArrayList<>(rooms.size());
        for (int i = 0; i < rooms.size(); i++) {
            RoomSpec spec = rooms.get(i);
            List<Long> supportedTiers = new ArrayList<>();
            for (int tierIndex = 0; tierIndex < capacityTiers.size(); tierIndex++) {
                if (spec.capacity() >= capacityTiers.get(tierIndex)) {
                    supportedTiers.add(tierIndex + 1L);
                }
            }
            int effectiveCapacity = Math.max(spec.capacity(), maxParticipants);
            domainRooms.add(new Room(i + 1L, effectiveCapacity, supportedTiers, List.of(), false));
        }

        return Problem.builder()
                .grid(grid)
                .people(people)
                .rooms(domainRooms)
                .events(events)
                .roomChangeBuffer(0)
                .weights(Weights.DEFAULT)
                .build();
    }

    private static long requiredCapacityTier(int students, List<Integer> sortedTiers, long impossibleTier) {
        for (int i = 0; i < sortedTiers.size(); i++) {
            if (sortedTiers.get(i) >= students) {
                return i + 1L;
            }
        }
        return impossibleTier;
    }

    private static int slotOf(int day, int period) {
        return day * SLOTS_PER_DAY + period;
    }

    private static List<Person.Busy> toTimetableBusy(Set<Integer> slots, int slotCount) {
        if (slots.isEmpty()) {
            return List.of();
        }
        BitSet bits = new BitSet(slotCount);
        for (int slot : slots) {
            if (slot >= 0 && slot < slotCount) {
                bits.set(slot);
            }
        }
        List<Person.Busy> busy = new ArrayList<>();
        for (int start = bits.nextSetBit(0); start >= 0; ) {
            int end = bits.nextClearBit(start);
            busy.add(new Person.Busy(new SlotRange(start, end), Person.Busy.Kind.TIMETABLE));
            start = bits.nextSetBit(end);
        }
        return busy;
    }

    private record CourseSpec(String id, String teacher, int lectures, int students) {
    }

    private record RoomSpec(String id, int capacity) {
    }
}
