package es.unex.jdisrest.distributed.rest;

import es.unex.jdisrest.distributed.rest.dto.TaskErrorPayload;
import es.unex.jdisrest.distributed.rest.dto.TaskResultPayload;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Where the task endpoints run: on the scheduler that {@link MasterSpringApp} declares, one
 * virtual thread per call, not on one of Reactor's bounded pools. With a pool of ten threads per
 * core, such as {@code boundedElastic}, the long-polls of idle workers can take every thread, and
 * the results of the busy workers then wait behind them until their requests time out.
 *
 * <p>No master is registered in the unit tests (building a real one starts Spring), so every
 * endpoint fails here with "No master instance available"; the thread that signals that failure
 * is the one the endpoint ran on.
 */
class TaskControllerSchedulerTest {

    @Test
    void everyEndpointRunsOnTheInjectedScheduler() {
        Scheduler injected = Schedulers.newSingle("injected-scheduler");
        try {
            TaskController controller = new TaskController(injected);
            TaskResultPayload result = new TaskResultPayload("worker-test", List.of(1.0), List.of(), 1L, null);

            assertRunsOn("injected-scheduler", controller.getNextTask("worker-test"));
            assertRunsOn("injected-scheduler", controller.submitResult(7, result));
            assertRunsOn("injected-scheduler",
                    controller.reportError(7, new TaskErrorPayload("worker-test", "evaluation failed")));
            assertRunsOn("injected-scheduler", controller.onRejectedRequest(
                    new ResponseStatusException(HttpStatus.BAD_REQUEST, "bad body"), exchangeWithTaskId("7")));
        } finally {
            injected.dispose();
        }
    }

    @Test
    void virtualThreadSchedulerRunsMoreBlockedCallsAtOnceThanABoundedPoolHasThreads()
            throws InterruptedException {
        Scheduler scheduler = new MasterSpringApp().virtualThreadScheduler();
        // boundedElastic runs at most ten calls per core at once and queues the rest.
        int longPolls = 10 * Runtime.getRuntime().availableProcessors() + 100;
        CountDownLatch running = new CountDownLatch(longPolls);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(longPolls);
        try {
            for (int i = 0; i < longPolls; i++) {
                Mono.fromCallable(() -> {
                    running.countDown();
                    return release.await(1, TimeUnit.MINUTES);
                }).subscribeOn(scheduler).doFinally(signal -> finished.countDown()).subscribe();
            }

            assertTrue(running.await(10, TimeUnit.SECONDS),
                    "only " + (longPolls - running.getCount()) + " of " + longPolls + " blocked calls run at once");
            assertEquals(42, Mono.fromCallable(() -> 42).subscribeOn(scheduler).block(Duration.ofSeconds(5)),
                    "a call made while all of them wait is answered at once");
        } finally {
            release.countDown();
            // Disposing shuts the executor down, which would interrupt the calls still waiting.
            finished.await(10, TimeUnit.SECONDS);
            scheduler.dispose();
        }
    }

    /** Asserts that the endpoint signals its outcome on a thread whose name starts with {@code threadPrefix}. */
    private static void assertRunsOn(String threadPrefix, Mono<?> endpoint) {
        AtomicReference<String> thread = new AtomicReference<>();
        endpoint.doOnEach(signal -> thread.compareAndSet(null, Thread.currentThread().getName()))
                .onErrorResume(e -> Mono.empty())
                .block(Duration.ofSeconds(5));
        assertNotNull(thread.get(), "the endpoint signalled nothing");
        assertTrue(thread.get().startsWith(threadPrefix), "the endpoint ran on " + thread.get());
    }

    /** An exchange whose matched route has the given {@code taskId}, as Spring leaves it after handler mapping. */
    private static ServerWebExchange exchangeWithTaskId(String taskId) {
        Map<String, String> templateVariables = Map.of("taskId", taskId);
        return (ServerWebExchange) Proxy.newProxyInstance(ServerWebExchange.class.getClassLoader(),
                new Class<?>[] {ServerWebExchange.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getAttribute")
                            && HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE.equals(args[0])) {
                        return templateVariables;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }
}
