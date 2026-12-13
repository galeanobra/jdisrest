package es.unex.jdisrest.distributed;

import es.unex.jdisrest.util.Log;

import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.zip.GZIPOutputStream;

/**
 * A log of the results a master accepts: a gzipped CSV with one row per result, written when the
 * master accepts it, which tells which worker evaluated each task, where it ran and how long the
 * evaluation took, for instance to find slow machines after a run. The columns are
 * {@value #HEADER}:
 * <ul>
 *   <li>{@code time}: when the master accepted the result, in UTC to the millisecond, such as
 *       {@code 2026-12-13T10:15:30.123Z};</li>
 *   <li>{@code task}: the identifier of the task;</li>
 *   <li>{@code worker}: the identifier the worker sent with the result, empty if it sent none;</li>
 *   <li>{@code address}: the address of the worker's latest heartbeat that gave one (see
 *       {@link AbstractMaster.WorkerEntry#heard}), as the worker reports it: the IP address for a
 *       {@link RestWorker}, the host name for the Python worker; empty if the worker has sent
 *       none;</li>
 *   <li>{@code evaluationTimeMs}: how long the worker says the evaluation took, in milliseconds
 *       measured by its own clock, empty if it does not say.</li>
 * </ul>
 * A field with a comma, a quote or a line break is quoted as RFC 4180 says. A result that the
 * master does not accept (answered with {@code 404} or {@code 422}) has no row.
 *
 * <p>{@link es.unex.jdisrest.config.ConfiguredMaster} writes the log as {@value #FILE} in the
 * traces folder of a run that has one. A program of its own sets a log with
 * {@link es.unex.jdisrest.distributed.rest.MasterFacade#setResultLog} after creating its master,
 * and closes it once the run has ended.
 *
 * <p>The file is flushed every {@value #FLUSH_EVERY} rows, so that a run that dies leaves the rows
 * up to then readable, although the file lacks the end of a gzip stream ({@code zcat} prints them
 * before it reports the unexpected end). If the file cannot be written, the log stops with a
 * warning and the run goes on. Rows that arrive after {@link #close()} are ignored. The methods
 * are thread-safe: the REST threads that accept results write the rows.
 */
public final class ResultLog implements Closeable {

    /** The name of the log in the traces folder of a run. */
    public static final String FILE = "results.csv.gz";

    /** The first line of the log. */
    public static final String HEADER = "time,task,worker,address,evaluationTimeMs";

    private static final int FLUSH_EVERY = 1000;
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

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
    public ResultLog(OutputStream output, String name) throws IOException {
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
    public static ResultLog open(Path file) throws IOException {
        Path folder = file.toAbsolutePath().getParent();
        if (folder != null) {
            Files.createDirectories(folder);
        }
        OutputStream output = Files.newOutputStream(file);
        try {
            return new ResultLog(output, file.toString());
        } catch (IOException | RuntimeException e) {
            output.close();
            throw e;
        }
    }

    /**
     * Notes an accepted result. Ignored once the log is closed, as a result accepted while the
     * run ends may be.
     *
     * @param time             when the master accepted it
     * @param task             the identifier of its task
     * @param worker           the worker that sent it, or {@code null} if it did not say
     * @param address          the address of the worker, or {@code null} or empty if unknown
     * @param evaluationTimeMs how long the worker says the evaluation took, or {@code null}
     */
    public synchronized void accepted(Instant time, long task, String worker, String address, Long evaluationTimeMs) {
        if (closed) {
            return;
        }
        write(String.join(",", TIME.format(time), Long.toString(task), field(worker), field(address),
                evaluationTimeMs == null ? "" : evaluationTimeMs.toString()));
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
     * A field of a row: as it is, quoted as RFC 4180 says if it holds a comma, a quote or a line
     * break, and empty for {@code null}.
     */
    static String field(String value) {
        if (value == null) {
            return "";
        }
        if (value.indexOf(',') < 0 && value.indexOf('"') < 0 && value.indexOf('\n') < 0 && value.indexOf('\r') < 0) {
            return value;
        }
        return '"' + value.replace("\"", "\"\"") + '"';
    }

    private void write(String row) {
        if (failed) {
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
            Log.warn("The log of results " + name + " stops: " + e.getMessage());
        }
    }
}
