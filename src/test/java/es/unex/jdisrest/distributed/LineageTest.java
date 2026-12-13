package es.unex.jdisrest.distributed;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.uma.jmetal.solution.doublesolution.DoubleSolution;
import org.uma.jmetal.solution.doublesolution.impl.DefaultDoubleSolution;
import org.uma.jmetal.util.bounds.Bounds;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static es.unex.jdisrest.distributed.ResultLogTest.lines;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The rows of {@link Lineage}: an offspring with its parents, the source of each value and the
 * positions the mutation changed; the initial and random solutions; a result that enters the
 * population and one that does not; the identifiers kept in the solutions; a log read before it is
 * closed (up to its last flush), the rows that arrive after the close, a file that cannot be
 * written, and a log opened in a folder that does not exist yet.
 */
class LineageTest {

    static DoubleSolution solution(Long task, double... values) {
        List<Bounds<Double>> bounds = Collections.nCopies(values.length, Bounds.create(-100.0, 100.0));
        DoubleSolution solution = new DefaultDoubleSolution(bounds, 2, 0);
        for (int i = 0; i < values.length; i++) {
            solution.variables().set(i, values[i]);
        }
        if (task != null) {
            solution.attributes().put(Lineage.IDENTIFIER, task);
        }
        return solution;
    }

    @Test
    void anOffspringRowHasItsParentsTheSourceOfEachValueTheMutatedPositionsAndItsValues() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        DoubleSolution first = solution(10L, 1, 2, 3, 4);
        DoubleSolution second = solution(11L, 5, 6, 3, 8);
        DoubleSolution crossed = solution(10L, 1, 6, 3, 8);  // a crossover child keeps a parent's attributes
        DoubleSolution child = solution(10L, 1, 6.5, 3, 8);

        try (Lineage lineage = new Lineage(output, "test")) {
            lineage.created(20, Lineage.Kind.OFFSPRING, 7, child, first, second, crossed);
        }

        assertAll(
                () -> assertEquals(List.of(Lineage.HEADER, "c,20,7,offspring,10,11,12=2,1,,,1.0 6.5 3.0 8.0"),
                        lines(output.toByteArray())),
                () -> assertEquals(20L, Lineage.identifier(child), "the child takes its own task"));
    }

    @Test
    void aValueThatNeitherParentHasComesFromNoneAndAnUnchangedChildHasNoMutatedPosition() {
        assertAll(
                () -> assertEquals("10=", Lineage.source(List.of(1.0, 2.0, 3.0), List.of(5.0, 6.0, 3.0),
                        List.of(1.0, 4.0, 3.0))),
                () -> assertEquals("12", Lineage.source(List.of(1, 0), List.of(0, 1), List.of(1, 1)),
                        "the bits of a binary variable, one value each"),
                () -> assertEquals("", Lineage.mutated(List.of(1.0, 4.0), List.of(1.0, 4.0))),
                () -> assertEquals("0;2", Lineage.mutated(List.of(1.0, 4.0, 2.0), List.of(1.5, 4.0, 0.0))));
    }

    @Test
    void initialAndRandomSolutionsHaveNoParentsAndTakeTheirTasks() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        DoubleSolution initial = solution(null, 1, 2);
        DoubleSolution random = solution(null, 7, 8);

        try (Lineage lineage = new Lineage(output, "test")) {
            lineage.initial(30, 0, initial);
            lineage.created(40, Lineage.Kind.RANDOM, 3, random, null, null, null);
        }

        assertAll(
                () -> assertEquals(List.of(Lineage.HEADER, "c,30,0,initial,,,,,,,1.0 2.0", "c,40,3,random,,,,,,,7.0 8.0"),
                        lines(output.toByteArray())),
                () -> assertEquals(30L, Lineage.identifier(initial)),
                () -> assertEquals(40L, Lineage.identifier(random)));
    }

    @Test
    void aResultRowSaysWhetherItEnteredThePopulationAndWhichMembersLeftIt() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        try (Lineage lineage = new Lineage(output, "test")) {
            lineage.result(9, 12, new double[] {100000.5, -3.25}, Set.of(1L, 2L, 3L), Set.of(1L, 3L, 9L));
            lineage.result(8, 13, new double[] {1.0, 2.0}, Set.of(1L, 3L, 9L), Set.of(1L, 3L, 9L));
            lineage.result(7, 14, new double[] {0.5, 0.5}, Set.of(1L, 3L, 9L), Set.of(7L, 9L));
        }

        assertEquals(List.of(Lineage.HEADER, "r,9,12,,,,,,1,2,100000.5 -3.25", "r,8,13,,,,,,0,,1.0 2.0",
                "r,7,14,,,,,,1,1;3,0.5 0.5"), lines(output.toByteArray()));
    }

    @Test
    void theTasksOfAPopulationAreThoseOfTheMembersThatHaveOne() {
        assertAll(
                () -> assertEquals(Set.of(4L, 6L), Lineage.identifiers(List.of(solution(4L, 1), solution(null, 2),
                        solution(6L, 3)))),
                () -> assertNull(Lineage.identifier(solution(null, 1))),
                () -> assertEquals(4L, Lineage.identifier(solution(4L, 1).copy()), "a copy keeps the task"));
    }

    @Test
    void aLogThatIsNotClosedCanBeReadUpToItsLastFlushEvery1000Rows() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Lineage lineage = new Lineage(output, "test");

        for (int task = 0; task < 1500; task++) {
            lineage.result(task, task + 1, new double[] {1.0}, Set.of(), Set.of());
        }

        List<String> lines = lines(output.toByteArray());
        assertAll(
                () -> assertEquals(1001, lines.size(), "the header and the first 1000 rows; the rest is still buffered"),
                () -> assertEquals("r,999,1000,,,,,,0,,1.0", lines.getLast()));
    }

    @Test
    void aRowNotedAfterTheCloseIsIgnoredWithoutAnException() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Lineage lineage = new Lineage(output, "test");
        lineage.result(1, 1, new double[] {1.0}, Set.of(), Set.of(1L));
        lineage.close();

        assertDoesNotThrow(() -> {
            lineage.result(2, 2, new double[] {1.0}, Set.of(), Set.of());
            lineage.close();
        });

        assertEquals(List.of(Lineage.HEADER, "r,1,1,,,,,,1,,1.0"), lines(output.toByteArray()));
    }

    @Test
    void aFileThatCannotBeWrittenStopsTheLogWithAWarningAndNoException() throws IOException {
        // The gzip header gets through, and everything after it fails.
        OutputStream failing = new OutputStream() {
            private int written;

            @Override
            public void write(int b) throws IOException {
                if (++written > 10) {
                    throw new IOException("disk full");
                }
            }
        };
        Lineage lineage = new Lineage(failing, "lineage.csv.gz");

        String warnings = AbstractMasterTest.stderrOf(() -> assertDoesNotThrow(() -> {
            for (int task = 0; task < 2500; task++) {
                lineage.result(task, task, new double[] {1.0}, Set.of(), Set.of());
            }
            lineage.close();
        }));

        assertTrue(warnings.contains("The lineage log lineage.csv.gz stops: disk full"), warnings);
        assertEquals(1, warnings.split("stops:", -1).length - 1, "one warning only: " + warnings);
    }

    @Test
    void openCreatesTheFolderAndReplacesAnEarlierLog(@TempDir Path folder) throws IOException {
        Path file = folder.resolve("traces").resolve(Lineage.FILE);
        try (Lineage first = Lineage.open(file)) {
            first.result(1, 1, new double[] {1.0}, Set.of(), Set.of());
        }

        try (Lineage second = Lineage.open(file)) {
            second.result(2, 1, new double[] {2.0}, Set.of(), Set.of(2L));
        }

        assertEquals(List.of(Lineage.HEADER, "r,2,1,,,,,,1,,2.0"), lines(Files.readAllBytes(file)));
    }
}
