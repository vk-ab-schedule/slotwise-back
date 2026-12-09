import ru.vk.itmo.scheduler.slotwise.datagen.DatasetGenerator;
import ru.vk.itmo.scheduler.slotwise.datagen.DatasetProfile;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.solver.ProgressListener;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SchedulingSolver;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveParams;
import ru.vk.itmo.scheduler.slotwise.domain.solver.SolveResult;
import ru.vk.itmo.scheduler.slotwise.domain.validation.ScheduleValidator;
import ru.vk.itmo.scheduler.slotwise.domain.validation.SoftConstraint;
import ru.vk.itmo.scheduler.slotwise.solver.cpsat.CpsatSolver;
import ru.vk.itmo.scheduler.slotwise.solver.greedy.GreedySolver;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;

public final class CompareSolvers {
    private record Solver(String name, SchedulingSolver algorithm) {
    }

    public static void main(String[] args) throws Exception {
        Solver[] solvers = {
                new Solver("greedy", new GreedySolver()),
                new Solver("CP-SAT", new CpsatSolver(new GreedySolver()))
        };
        var warmup = DatasetGenerator.problem(DatasetProfile.S, 1L);
        for (var solver : solvers) {
            solver.algorithm().solve(warmup, new SolveParams(Duration.ofSeconds(1), 1L), ProgressListener.NONE);
        }
        System.out.printf("JDK %s | %s %s | %d logical CPUs%n",
                Runtime.version(), System.getProperty("os.name"), System.getProperty("os.arch"),
                Runtime.getRuntime().availableProcessors());
        int pair = 0;
        try (var csv = new PrintWriter(Files.newBufferedWriter(Path.of(args[0])))) {
            csv.println("dataset,events,seed,limit_seconds,solver,wall_ms,status,assigned,U,P,hard_violations,best_bound,teacher_gaps_hours,commission_load_range_hours,commission_load_stddev_hours");
            for (var profile : new DatasetProfile[]{DatasetProfile.S, DatasetProfile.M, DatasetProfile.TIGHT, DatasetProfile.L}) {
                for (String seedText : args[1].split(",")) {
                    long seed = Long.parseLong(seedText);
                    var problem = DatasetGenerator.problem(profile, seed);
                    for (String limitText : args[2].split(",")) {
                        int limit = Integer.parseInt(limitText);
                        var params = new SolveParams(Duration.ofSeconds(limit), seed);
                        int first = pair++ % solvers.length;
                        run(csv, profile, problem, seed, limit, params, solvers[first]);
                        run(csv, profile, problem, seed, limit, params, solvers[1 - first]);
                    }
                }
            }
            if (csv.checkError()) {
                throw new IllegalStateException("Could not write benchmark CSV");
            }
        }
    }

    private static void run(PrintWriter csv, DatasetProfile profile, Problem problem, long seed,
                            int limit, SolveParams params, Solver solver) {
        long start = System.nanoTime();
        SolveResult result;
        try {
            result = solver.algorithm().solve(problem, params, ProgressListener.NONE);
        } catch (RuntimeException | OutOfMemoryError error) {
            double elapsed = (System.nanoTime() - start) / 1_000_000.0;
            Throwable cause = error;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            String status = cause instanceof OutOfMemoryError ? "ERROR_OOM" : "ERROR";
            csv.printf(Locale.ROOT, "%s,%d,%d,%d,%s,%.3f,%s,,,,,,,,%n",
                    profile, problem.events().size(), seed, limit, solver.name(), elapsed, status);
            csv.flush();
            System.out.printf(Locale.ROOT, "%-5s %2ds %-6s %9.3f ms  %s%n",
                    profile, limit, solver.name(), elapsed, status);
            error.printStackTrace(System.err);
            return;
        }
        double milliseconds = (System.nanoTime() - start) / 1_000_000.0;
        if (result.score().isEmpty()) {
            csv.printf(Locale.ROOT, "%s,%d,%d,%d,%s,%.3f,%s,,,,,,,,%n",
                    profile, problem.events().size(), seed, limit, solver.name(), milliseconds, result.status());
        } else {
            var validation = ScheduleValidator.validate(problem, result.assignments());
            var score = validation.score();
            var raw = validation.rawPenalties();
            String bound = result.penaltyBound().isPresent() ? Long.toString(result.penaltyBound().getAsLong()) : "";
            csv.printf(Locale.ROOT, "%s,%d,%d,%d,%s,%.3f,%s,%d,%d,%d,%d,%s,%.4f,%.4f,%.4f%n",
                    profile, problem.events().size(), seed, limit, solver.name(), milliseconds, result.status(),
                    result.assignments().size(), score.unassigned(), score.penalty(), validation.violations().size(), bound,
                    raw.getOrDefault(SoftConstraint.S1, 0L) / 60.0,
                    raw.getOrDefault(SoftConstraint.S2, 0L) / 60.0, validation.commissionLoadStdDevMinutes() / 60.0);
            if (!validation.feasible() || !result.score().orElseThrow().equals(score)) {
                throw new IllegalStateException("Result did not match the shared validator: " + solver.name());
            }
        }
        csv.flush();
        System.out.printf(Locale.ROOT, "%-5s %2ds %-6s %9.3f ms  %s  %s%n",
                profile, limit, solver.name(), milliseconds, result.status(), result.score().map(Object::toString).orElse("-"));
    }
}
