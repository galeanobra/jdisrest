package es.unex.jdisrest.distributed;

import org.uma.jmetal.parallel.asynchronous.task.ParallelTask;
import org.uma.jmetal.problem.Problem;
import es.unex.jdisrest.util.Timings;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * REST-based master for <em>steady-state</em> multi-objective evolutionary algorithms.
 *
 * <p>Extends {@link AbstractMaster} with the steady-state task-dispatch protocol and
 * implements {@link SteadyStateAlgorithm} to drive the algorithm main loop. In the steady-state
 * model, workers operate independently: as soon as one evaluation finishes the worker
 * immediately requests the next task without waiting for a generation barrier.
 *
 * <h2>Registration</h2>
 * Spring Boot beans ({@code TaskController}, {@code WorkerController},
 * {@code WatchdogScheduler}) are instantiated by the Spring IoC container while the
 * {@link AbstractMaster} constructor starts the REST server, before this constructor registers
 * the master. {@link #getInstance()} is the static bridge through which they reach it. The REST
 * layer of a JVM serves one master at a time, steady-state or generational: another master can
 * be created only once this one has been shut down, and then takes its place (see
 * {@link AbstractMaster#AbstractMaster(String, int)}).
 *
 * <h2>Task-creation lock</h2>
 * {@link #claimNextTask(String, int)} may be invoked concurrently from multiple
 * request threads of the REST layer when several workers poll for work
 * simultaneously. The {@link #taskCreationLock} guard ensures that
 * {@link #createNewTask()} is called by at most one thread at a time, preventing
 * duplicate offspring from being generated in parallel. A request whose worker gives it up
 * while it waits for the lock creates nothing once it gets it (see
 * {@link #claimNextTask(String, int)}).
 *
 * @param <T> type of {@link ParallelTask} managed by this master
 * @param <R> type of the final algorithm result
  * @author Jesús Galeano Brajones (Universidad de Extremadura)
 */
public abstract class SteadyStateMaster<T extends ParallelTask<?>, R> extends AbstractMaster<T, R> implements SteadyStateAlgorithm<T, R> {

    /**
     * How often {@link #waitForComputedTask()} checks whether a stop has been requested
     * ({@link #requestStop()}): the algorithm thread notices a stop at most this long after it
     * arrives, at the cost of waking up five times a second while it waits for results.
     */
    private static final Duration STOP_CHECK_INTERVAL = Duration.ofMillis(200);

    /**
     * Returns the master the REST layer serves, if it is a {@code SteadyStateMaster}, so that
     * Spring beans can delegate to it.
     *
     * @return the master, or {@code null} if the REST layer serves no master (none has finished
     *         its constructor yet, or the one that has is being replaced) or a generational one
     */
    public static SteadyStateMaster<?, ?> getInstance() {
        return servedMaster() instanceof SteadyStateMaster<?, ?> master ? master : null;
    }

    /** The optimization problem whose {@code evaluate()} method workers will invoke. */
    protected Problem problem;

    /**
     * Mutex that serializes on-demand task creation inside {@link #claimNextTask}.
     *
     * <p>When the pending queue is empty and the algorithm is still running, multiple
     * request threads (the virtual threads {@code TaskController} runs its handlers on) may
     * attempt to call {@link #createNewTask()} concurrently. This
     * lock ensures only one thread enters the task-creation critical section at a time.
     * After acquiring the lock each thread re-checks the queue ({@code double-checked
     * locking} pattern) to avoid generating a task if another thread has already done so.
     */
    private final Object taskCreationLock = new Object();

    // ── Constructor ───────────────────────────────────────────────────────────

    /**
     * Initializes the master, starts the Spring Boot REST server (via
     * {@link AbstractMaster}), and registers this instance as the master the REST layer serves.
     *
     * @param host    the hostname or IP address to advertise in the discovery file
     * @param port    the HTTP port the REST server should listen on
     * @param problem the optimization problem to be solved
     * @throws IllegalStateException if another master of this JVM has not been shut down, or if
     *                               the REST server cannot be started
     */
    public SteadyStateMaster(String host, int port, Problem problem) {
        super(host, port);
        this.problem = problem;
        register();
    }

    /**
     * Creates a master without a REST server, not registered with the REST layer, for the tests
     * of this package (see {@link AbstractMaster#AbstractMaster()}).
     *
     * @param problem the optimization problem to be solved
     */
    SteadyStateMaster(Problem problem) {
        super();
        this.problem = problem;
    }

    // ── REST API (called by TaskController) ───────────────────────────────────

    /**
     * Handles a worker's request for the next evaluation task.
     *
     * <p>This method is called from a virtual thread by {@code TaskController} (see
     * {@code MasterSpringApp.virtualThreadScheduler()}) — never from the WebFlux event-loop
     * thread — so blocking is safe.
     *
     * <p>The dispatch sequence is:
     * <ol>
     *   <li>Number the request ({@link #requested}).</li>
     *   <li>Try a non-blocking poll on the pending queue.</li>
     *   <li>If the queue is empty, the algorithm is still running and the worker has not given
     *       the request up ({@link #isGivenUp}: it has sent a newer one), acquire
     *       {@link #taskCreationLock} and re-check both (double-checked locking): the worker
     *       may have given the request up while it waited for the lock, typically because
     *       creating tasks for many workers that asked at once took longer than they wait. If
     *       the queue is still empty and the request still awaited, call
     *       {@link #createNewTask()} to generate fresh offspring.</li>
     *   <li>If still no task (e.g., stopping condition was met between steps 2 and 3), and the
     *       request has not been given up, perform a timed poll for up to
     *       {@code timeoutSeconds} — this is the long-polling window.</li>
     *   <li>If a task was obtained, hand it out ({@link #handOut}): it moves to
     *       {@link #inFlightTasks}, held by the worker, and the worker's previous task goes
     *       back to the queue if it is still in flight; unless the worker has given the request
     *       up meanwhile, in which case the task goes back to the queue and the request gets
     *       nothing.</li>
     * </ol>
     *
     * <p>Once the master needs no more results ({@link #needsNoMoreResults()}: a stop has been
     * requested, or the algorithm has ended its run) it hands out nothing, since the result
     * would be refused: it returns {@code null} at once, and drops a task obtained in the
     * meantime (from the queue, such as the spare child {@link #createNewTask()} left there, or
     * during the long-poll) instead of putting it in flight. It does not check
     * {@link #isFinished()}, which REST threads may see {@code true} while the loop still waits
     * for the result that lets it notice its stopping criterion. {@code TaskController} checks
     * {@link #isFinished()} before calling this method, so the worker gets {@code 410 Gone} on
     * its next request; one whose request passed that check just before the end gets
     * {@code 204 No Content} first. A stop or an end that lands between the last check here and
     * the dispatch still lets that one task out; its result is then refused by
     * {@link #submitResult(long, String, java.util.function.Consumer)}.
     *
     * <p>Until the algorithm is ready ({@link #isReady()}) it also returns {@code null} at once,
     * without consulting the stopping condition or creating a task: the worker gets
     * {@code 204 No Content} and asks again a few seconds later.
     *
     * <p>A request whose worker has given it up returns {@code null} as soon as the master
     * notices, so it creates no task, does not wait in the long-poll and holds no task; nobody
     * reads its answer.
     *
     * @param workerId       the unique identifier of the requesting worker
     * @param timeoutSeconds maximum time in seconds to wait for a task if none is
     *                       immediately available (long-poll window)
     * @return the next task for the worker to evaluate, or {@code null} if no task
     *         became available within {@code timeoutSeconds}, the algorithm is not ready
     *         yet, the master needs no more results or the worker has given the request up
     *         (the HTTP layer returns {@code 204 No Content} in that case)
     * @throws InterruptedException if the thread is interrupted while waiting
     */
    public T claimNextTask(String workerId, int timeoutSeconds) throws InterruptedException {
        long request = requested(workerId);
        if (needsNoMoreResults() || !isReady()) {
            return null;  // 410 Gone, or 204 until the algorithm can serve
        }
        T task = pendingTaskQueue.poll();

        if (task == null && !isGivenUp(workerId, request) && stoppingConditionIsNotMet()) {
            synchronized (taskCreationLock) {
                // Re-check after acquiring the lock: another thread may have created tasks, and
                // the worker may have given this request up while it waited for the lock
                if (!isGivenUp(workerId, request)) {
                    task = pendingTaskQueue.poll();
                    if (task == null && stoppingConditionIsNotMet()) {
                        task = createNewTask();
                    }
                }
            }
        }

        // Long-poll fallback: wait if the algorithm is still running but produced nothing
        if (task == null && !isGivenUp(workerId, request)) {
            task = pendingTaskQueue.poll(timeoutSeconds, TimeUnit.SECONDS);
        }
        if (task == null || needsNoMoreResults()) {
            return null;  // nothing, or a stop or the end arrived meanwhile: hand nothing out
        }
        // In flight and held by the worker, unless the worker has given the request up meanwhile
        return handOut(workerId, request, task) ? task : null;
    }

    // ── SteadyStateAlgorithm implementation ────────────────────────────────────────────

    /**
     * Enqueues all tasks in {@code initialTasks} into the pending queue.
     * Called once at algorithm startup by the default {@link SteadyStateAlgorithm#run()} loop.
     *
     * @param initialTasks the initial population of tasks to dispatch
     */
    @Override
    public void submitInitialTasks(List<T> initialTasks) {
        initialTasks.forEach(this::submitTask);
    }

    /**
     * Blocks until a worker delivers a result by posting to
     * {@code POST /api/v1/tasks/{id}/result}, which moves the task to
     * {@link #completedTaskQueue}.
     *
     * <p>Returns {@code null} once a stop has been requested ({@link #requestStop()}),
     * which it notices within 200 ms, leaving unprocessed in the queue any result still there
     * (even one it was taking at that moment). It also returns {@code null}, restoring the
     * interrupt flag, if the thread is interrupted while waiting. Either way the default
     * {@link SteadyStateAlgorithm#run()} loop ends.
     *
     * <p>Subclasses that override this method must keep returning {@code null} after a stop:
     * no result arrives once the stop is requested, so a plain {@code take()} would block
     * {@code run()} forever.
     *
     * @return the completed task with objectives and constraints populated, or
     *         {@code null} if stopped or interrupted
     */
    @Override
    public T waitForComputedTask() {
        try {
            return stopRequest.takeUnlessStopped(completedTaskQueue, STOP_CHECK_INTERVAL);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * Processes a completed task result by integrating it into the algorithm state
     * (population, archive, etc.). Must be implemented by concrete algorithm subclasses.
     *
     * @param task the completed task returned by {@link #waitForComputedTask()}
     */
    @Override
    public abstract void processComputedTask(T task);

    /**
     * Adds a single task to the pending queue.
     *
     * @param task the task to enqueue
     */
    @Override
    public void submitTask(T task) {
        pendingTaskQueue.add(task);
    }

    /**
     * Creates the next evaluation task by applying crossover and mutation to the current
     * population. Must be implemented by concrete algorithm subclasses.
     *
     * <p>Implementations should be synchronized on the population and may enqueue a spare
     * offspring directly into {@link #pendingTaskQueue} to improve throughput when multiple
     * workers are available.
     *
     * @return a new unevaluated task
     */
    @Override
    public abstract T createNewTask();

    /**
     * Non-blocking poll on the pending task queue.
     *
     * @return the next pending task, or {@code null} if none is available immediately
     */
    @Override
    public T getPendingTask() {
        return pendingTaskQueue.poll();
    }

    /**
     * Returns {@code true} while the algorithm stopping condition has not been reached.
     * Must be implemented by concrete algorithm subclasses.
     *
     * @return {@code true} if the algorithm should continue
     */
    @Override
    public abstract boolean stoppingConditionIsNotMet();

    /**
     * Returns the number of registered workers that are currently idle (not evaluating
     * any task) and have been heard from within the last {@link Timings#WORKER_TIMEOUT_S}
     * seconds.
     *
     * <p>A worker is considered idle when its {@link WorkerEntry#currentTaskId} is
     * {@code -1}. This information can be used by callers to decide whether to pre-fill
     * the pending queue with extra tasks.
     *
     * @return the count of currently idle, recently-active workers
     */
    @Override
    public int numIdleWorkers() {
        Instant threshold = Instant.now().minusSeconds(Timings.WORKER_TIMEOUT_S);
        return (int) workerRegistry.values().stream().filter(e -> e.lastSeen.isAfter(threshold) && e.currentTaskId < 0).count();
    }
}
