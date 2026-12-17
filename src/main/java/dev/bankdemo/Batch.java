package dev.bankdemo;

import dev.bankdemo.model.Request;
import dev.bankdemo.model.Result;
import dev.bankdemo.service.TransactionService;

import java.util.Iterator;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

final class Batch {
    private static final int IN_FLIGHT_LIMIT = 256;

    private Batch() {}

    static void run(TransactionService service, Iterable<Request> requests, int workers, Consumer<Result> consume)
            throws InterruptedException, ExecutionException {
        if (workers < 1) throw new IllegalArgumentException("Worker count must be positive");
        AtomicInteger sequence = new AtomicInteger();
        var pool = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(IN_FLIGHT_LIMIT),
                work -> new Thread(work, "bank-worker-" + sequence.incrementAndGet()));
        var completions = new ExecutorCompletionService<Result>(pool);
        Iterator<Request> remaining = requests.iterator();
        int pending = 0;
        Throwable failure = null;
        try {
            while (remaining.hasNext() || pending > 0) {
                while (pending < IN_FLIGHT_LIMIT && remaining.hasNext()) {
                    Request request = remaining.next();
                    completions.submit(() -> service.process(request));
                    pending++;
                }
                consume.accept(completions.take().get());
                pending--;
            }
        } catch (Throwable error) {
            failure = error;
            throw error;
        } finally {
            pool.shutdownNow();
            try {
                if (!pool.awaitTermination(30, TimeUnit.SECONDS)) {
                    var timeout = new IllegalStateException("Worker pool did not stop");
                    if (failure != null) failure.addSuppressed(timeout);
                    else throw timeout;
                }
            } catch (InterruptedException interrupted) {
                if (failure != null) {
                    failure.addSuppressed(interrupted);
                    Thread.currentThread().interrupt();
                } else {
                    throw interrupted;
                }
            }
        }
    }
}
