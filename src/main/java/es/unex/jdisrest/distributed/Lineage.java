package es.unex.jdisrest.distributed;

import es.unex.jdisrest.util.Log;
import es.unex.jdisrest.util.SolutionVariables;
import org.uma.jmetal.solution.Solution;

import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;
import java.util.zip.GZIPOutputStream;

/**
 * The lineage log of a steady-state algorithm: a gzipped CSV with a row when each solution is
 * created, with its parents and what the crossover and the mutation did to it, and a row when its
 * result is processed, with its objectives and what it did to the population. It lets the
 * variation operators be studied after the run: how often a child enters the population, which
 * parent each value of a child comes from, how many values the mutation changes, how long the
 * solutions of a lineage survive.
 *
 * <p>Each solution is known by the identifier of its task, which the log keeps in the solution's
 * attribute {@value #IDENTIFIER}. jMetal copies the attributes with a solution, so the members of
 * the population, which are copies, and the children of the crossover keep it. The columns are
 * {@value #HEADER}:
 * <ul>
 *   <li>{@code c} rows, when a solution is created. {@code evaluation} is the number of results
 *       processed so far; {@code kind} is {@code initial} (a solution of the initial population),
 *       {@code random} (a random solution, created while the population holds two members or
 *       fewer) or {@code offspring} (a child of two parents of the population or, in a run started
 *       from given solutions ({@link SteadyStateEvolutionaryAlgorithm#setInitialSolutions}), a
 *       child created while the population holds two members or fewer, whose two parents are
 *       initial solutions, possibly the same one); {@code parent1} and {@code parent2} are the
 *       tasks of the parents of an offspring; {@code source} has one
 *       character per value of the solution's flat vector ({@link SolutionVariables#flatten}) after
 *       the crossover: {@code 1} or {@code 2} if it is the value of that parent, {@code =} if both
 *       parents have that value, and {@code 0} if neither has it (a crossover that combines the
 *       values, such as SBX); {@code mutated} has the positions of the flat vector, from 0, whose
 *       value the mutation changed, separated by {@code ;}; {@code values} has the flat vector
 *       that is evaluated, after the mutation, separated by spaces.</li>
 *   <li>{@code r} rows, when the result of a solution is processed. {@code evaluation} counts it;
 *       {@code entered} is {@code 1} if the solution is in the population afterwards and
 *       {@code 0} otherwise; {@code removed} has the tasks of the solutions that left the
 *       population, separated by {@code ;}; {@code values} has the objectives, separated by
 *       spaces.</li>
 * </ul>
 * The other columns of a row are empty. Offspring that repeat a member of the population, which
 * are bred again (see {@link SteadyStateEvolutionaryAlgorithm#createNewTask}), have no row: only
 * the solutions that are evaluated do.
 *
 * <p>{@link SteadyStateEvolutionaryAlgorithm#setLineage} writes it, for the solutions that class
 * creates: those of NSGA-II and SMS-EMOA. {@link es.unex.jdisrest.config.ConfiguredMaster} keeps
 * one as {@value #FILE} in the traces folder of a run whose file sets {@code lineage = true}.
 *
 * <p>The file is flushed every {@value #FLUSH_EVERY} rows, so that a run that dies leaves the rows
 * up to then readable, although the file lacks the end of a gzip stream. If it cannot be written,
 * the log stops with a warning and the run goes on. Rows that arrive after {@link #close()} are
 * ignored. The methods are thread-safe: the REST threads that create tasks and the algorithm
 * thread that processes the results write the rows.
 */
public final class Lineage implements Closeable {

    /** The name of the log in the traces folder of a run. */
    public static final String FILE = "lineage.csv.gz";

    /** The attribute of a solution that keeps the identifier of its task in the log. */
    public static final String IDENTIFIER = "jdisrest.lineage.task";

    /** The first line of the log. */
    public static final String HEADER = "event,task,evaluation,kind,parent1,parent2,source,mutated,entered,removed,values";

    private static final int FLUSH_EVERY = 1000;

    /** How a solution was created: the {@code kind} column of its row. */
    public enum Kind {
        /** A solution of the initial population. */
        INITIAL("initial"),
        /** A random solution, created while the population is too small to mate. */
        RANDOM("random"),
        /** A child of two parents: of the population or, in a run started from given solutions, initial ones. */
        OFFSPRING("offspring");

        private final String label;

        Kind(String label) {
            this.label = label;
        }

        /**
         * The value of the {@code kind} column.
         *
         * @return for instance {@code offspring}
         */
        public String label() {
            return label;
        }
    }

    private final Writer writer;
    private final String name;
    private int unflushed;
    private boolean failed;
    private boolean closed;

    /**
     * A log written to {@code output}, compressed; the header is written at once.
     *
     * @param output where the gzipped CSV goes; closed with the log
     * @param name   what the warnings call the log, such as the path of its file
     * @throws IOException if the start of the gzip stream or the header cannot be written
     */
    public Lineage(OutputStream output, String name) throws IOException {
        this.writer = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(output, 1 << 16, true),
                StandardCharsets.UTF_8), 1 << 16);
        this.name = name;
        writer.write(HEADER);
        writer.write('\n');
    }

    /**
     * A log in {@code file}, which is replaced if it exists; its folder is created if needed.
     *
     * @param file the file of the log
     * @return the log
     * @throws IOException if the folder or the file cannot be created
     */
    public static Lineage open(Path file) throws IOException {
        Path folder = file.toAbsolutePath().getParent();
        if (folder != null) {
            Files.createDirectories(folder);
        }
        OutputStream output = Files.newOutputStream(file);
        try {
            return new Lineage(output, file.toString());
        } catch (IOException | RuntimeException e) {
            output.close();
            throw e;
        }
    }

    /**
     * The task of a solution in the log.
     *
     * @param solution the solution
     * @return the identifier in its attribute {@value #IDENTIFIER}, or {@code null} if it has none
     */
    public static Long identifier(Solution<?> solution) {
        return solution.attributes().get(IDENTIFIER) instanceof Long task ? task : null;
    }

    /**
     * The tasks of the solutions that have one.
     *
     * @param solutions the solutions, such as a population
     * @return their identifiers ({@link #identifier}), without the solutions that have none
     */
    public static Set<Long> identifiers(Collection<? extends Solution<?>> solutions) {
        Set<Long> tasks = new HashSet<>();
        for (Solution<?> solution : solutions) {
            Long task = identifier(solution);
            if (task != null) {
                tasks.add(task);
            }
        }
        return tasks;
    }

    /**
     * Notes a solution of the initial population and gives it its task.
     *
     * @param task       the identifier of its task
     * @param evaluation the results processed so far
     * @param solution   the solution
     */
    public synchronized void initial(long task, int evaluation, Solution<?> solution) {
        solution.attributes().put(IDENTIFIER, task);
        write(row("c", task, evaluation, Kind.INITIAL.label, "", "", "", "", "", "",
                values(SolutionVariables.flatten(solution))));
    }

    /**
     * Notes a new solution and gives it its task.
     *
     * @param task       the identifier of its task
     * @param kind       how it was created
     * @param evaluation the results processed so far
     * @param child      the solution that is evaluated, after the mutation
     * @param parent1    the first parent, or {@code null} if it has none
     * @param parent2    the second parent, or {@code null}
     * @param crossed    the child after the crossover and before the mutation, or {@code null} if
     *                   there was none, as for a random solution
     */
    public synchronized void created(long task, Kind kind, int evaluation, Solution<?> child, Solution<?> parent1,
            Solution<?> parent2, Solution<?> crossed) {
        child.attributes().put(IDENTIFIER, task);
        List<Number> variables = SolutionVariables.flatten(child);
        String source = "";
        String changed = "";
        if (crossed != null) {
            List<Number> beforeMutation = SolutionVariables.flatten(crossed);
            if (parent1 != null && parent2 != null) {
                source = source(SolutionVariables.flatten(parent1), SolutionVariables.flatten(parent2), beforeMutation);
            }
            changed = mutated(beforeMutation, variables);
        }
        write(row("c", task, evaluation, kind.label, parent1 == null ? "" : text(identifier(parent1)),
                parent2 == null ? "" : text(identifier(parent2)), source, changed, "", "", values(variables)));
    }

    /**
     * Notes a result once the algorithm has processed it.
     *
     * @param task       the identifier of its task
     * @param evaluation the results processed, this one included
     * @param objectives the objectives of the result
     * @param before     the tasks of the population before processing it
     * @param after      the tasks of the population afterwards
     */
    public synchronized void result(long task, int evaluation, double[] objectives, Set<Long> before, Set<Long> after) {
        StringJoiner removed = new StringJoiner(";");
        before.stream().filter(member -> !after.contains(member)).sorted()
                .forEach(member -> removed.add(Long.toString(member)));
        StringJoiner values = new StringJoiner(" ");
        for (double objective : objectives) {
            values.add(Double.toString(objective));
        }
        write(row("r", task, evaluation, "", "", "", "", "", after.contains(task) ? "1" : "0", removed.toString(),
                values.toString()));
    }

    /** Writes the rows still buffered and closes the log; later calls do nothing. */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            writer.close();
        } catch (IOException e) {
            fail(e);
        }
    }

    /**
     * For each value of a child after the crossover, the parent it comes from: {@code 1},
     * {@code 2}, {@code =} if both parents have it, or {@code 0} if neither does.
     */
    static String source(List<Number> parent1, List<Number> parent2, List<Number> child) {
        StringBuilder source = new StringBuilder(child.size());
        for (int i = 0; i < child.size(); i++) {
            boolean first = i < parent1.size() && same(child.get(i), parent1.get(i));
            boolean second = i < parent2.size() && same(child.get(i), parent2.get(i));
            source.append(first && second ? '=' : first ? '1' : second ? '2' : '0');
        }
        return source.toString();
    }

    /** The positions whose value the mutation changed, from 0, separated by {@code ;}. */
    static String mutated(List<Number> before, List<Number> after) {
        StringJoiner positions = new StringJoiner(";");
        for (int i = 0; i < after.size(); i++) {
            if (i >= before.size() || !same(before.get(i), after.get(i))) {
                positions.add(Integer.toString(i));
            }
        }
        return positions.toString();
    }

    private static boolean same(Number a, Number b) {
        return Double.compare(a.doubleValue(), b.doubleValue()) == 0;
    }

    private static String values(List<Number> variables) {
        StringJoiner values = new StringJoiner(" ");
        variables.forEach(value -> values.add(value.toString()));
        return values.toString();
    }

    private static String text(Long task) {
        return task == null ? "" : task.toString();
    }

    private static String row(String event, long task, int evaluation, String kind, String parent1, String parent2,
            String source, String mutated, String entered, String removed, String values) {
        return String.join(",", event, Long.toString(task), Integer.toString(evaluation), kind, parent1, parent2,
                source, mutated, entered, removed, values);
    }

    private void write(String row) {
        if (closed || failed) {
            return;
        }
        try {
            writer.write(row);
            writer.write('\n');
            if (++unflushed >= FLUSH_EVERY) {
                writer.flush();
                unflushed = 0;
            }
        } catch (IOException e) {
            fail(e);
        }
    }

    private void fail(IOException e) {
        if (!failed) {
            failed = true;
            Log.warn("The lineage log " + name + " stops: " + e.getMessage());
        }
    }
}
