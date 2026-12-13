package es.unex.jdisrest.distributed;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The rows of {@link ResultLog}: the time in UTC to the millisecond, the empty columns of a
 * worker without an address or an evaluation time, the quoting of RFC 4180, a log read before it
 * is closed (up to its last flush), the rows that arrive after the close, a file that cannot be
 * written, and a log opened in a folder that does not exist yet.
 */
class ResultLogTest {

    private static final Instant TIME = Instant.parse("2026-12-13T10:15:30.123456Z");

    /** The complete lines of a gzipped log, as far as it can be read. */
    static List<String> lines(byte[] log) throws IOException {
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        try (GZIPInputStream input = new GZIPInputStream(new ByteArrayInputStream(log))) {
            input.transferTo(text);
        } catch (EOFException e) {
            // A log that was not closed ends at its last flush, without the end of the gzip stream.
        }
        List<String> lines = new ArrayList<>(List.of(text.toString(StandardCharsets.UTF_8).split("\n", -1)));
        lines.removeLast();  // what follows the last line break: empty, or a line not flushed whole
        return lines;
    }

    @Test
    void eachAcceptedResultIsARowWithTheTimeInUtcToTheMillisecond() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        try (ResultLog log = new ResultLog(output, "test")) {
            log.accepted(TIME, 445220, "worker-1", "10.0.0.5", 61234L);
            log.accepted(Instant.parse("2026-12-13T11:00:00Z"), 445221, "worker-2", "node02", 5L);
        }

        assertEquals(List.of(ResultLog.HEADER,
                        "2026-12-13T10:15:30.123Z,445220,worker-1,10.0.0.5,61234",
                        "2026-12-13T11:00:00.000Z,445221,worker-2,node02,5"),
                lines(output.toByteArray()));
    }

    @Test
    void aMissingAddressOrEvaluationTimeLeavesItsColumnEmpty() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        try (ResultLog log = new ResultLog(output, "test")) {
            log.accepted(TIME, 7, "worker-py-01", "", null);
            log.accepted(TIME, 8, null, null, null);
        }

        assertEquals(List.of(ResultLog.HEADER,
                        "2026-12-13T10:15:30.123Z,7,worker-py-01,,",
                        "2026-12-13T10:15:30.123Z,8,,,"),
                lines(output.toByteArray()));
    }

    @Test
    void aFieldWithACommaAQuoteOrALineBreakIsQuotedAsRfc4180Says() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        try (ResultLog log = new ResultLog(output, "test")) {
            log.accepted(TIME, 9, "a,\"b\"", "host", 1L);
        }

        assertAll(
                () -> assertEquals("2026-12-13T10:15:30.123Z,9,\"a,\"\"b\"\"\",host,1",
                        lines(output.toByteArray()).getLast()),
                () -> assertEquals("\"line\nbreak\"", ResultLog.field("line\nbreak")),
                () -> assertEquals("\"carriage\rreturn\"", ResultLog.field("carriage\rreturn")),
                () -> assertEquals("plain", ResultLog.field("plain")),
                () -> assertEquals("", ResultLog.field(null)));
    }

    @Test
    void aResultNotedAfterTheCloseIsIgnoredWithoutAnException() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ResultLog log = new ResultLog(output, "test");
        log.accepted(TIME, 1, "w", "h", 1L);
        log.close();

        assertDoesNotThrow(() -> {
            log.accepted(TIME, 2, "w", "h", 1L);  // accepted while the run ends
            log.close();
        });

        assertEquals(List.of(ResultLog.HEADER, "2026-12-13T10:15:30.123Z,1,w,h,1"), lines(output.toByteArray()));
    }

    @Test
    void aLogThatIsNotClosedCanBeReadUpToItsLastFlushEvery1000Rows() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ResultLog log = new ResultLog(output, "test");

        for (int task = 0; task < 1500; task++) {
            log.accepted(TIME, task, "w", "h", (long) task);
        }

        List<String> lines = lines(output.toByteArray());
        assertAll(
                () -> assertEquals(1001, lines.size(), "the header and the first 1000 rows; the rest is still buffered"),
                () -> assertEquals("2026-12-13T10:15:30.123Z,999,w,h,999", lines.getLast()));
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
        ResultLog log = new ResultLog(failing, "results.csv.gz");

        String warnings = AbstractMasterTest.stderrOf(() -> assertDoesNotThrow(() -> {
            for (int task = 0; task < 2500; task++) {
                log.accepted(TIME, task, "w", "h", 1L);
            }
            log.close();
        }));

        assertTrue(warnings.contains("The log of results results.csv.gz stops: disk full"), warnings);
        assertEquals(1, warnings.split("stops:", -1).length - 1, "one warning only: " + warnings);
    }

    @Test
    void openCreatesTheFolderAndReplacesAnEarlierLog(@TempDir Path folder) throws IOException {
        Path file = folder.resolve("traces").resolve(ResultLog.FILE);
        try (ResultLog first = ResultLog.open(file)) {
            first.accepted(TIME, 1, "w", "h", 1L);
        }

        try (ResultLog second = ResultLog.open(file)) {
            second.accepted(TIME, 2, "w", "h", 2L);
        }

        assertEquals(List.of(ResultLog.HEADER, "2026-12-13T10:15:30.123Z,2,w,h,2"),
                lines(Files.readAllBytes(file)));
    }
}
