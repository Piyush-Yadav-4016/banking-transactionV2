package dev.bankdemo;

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
        AtomicInteger sequence = new AtomicInteger();
        var pool = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(IN_FLIGHT_LIMIT),
                work -> new Thread(work, "bank-worker-" + sequence.incrementAndGet()));
        var completions = new ExecutorCompletionService<Result>(pool);
        Iterator<Request> remaining = requests.iterator();
        int pending = 0;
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
        } finally {
            pool.shutdownNow();
            if (!pool.awaitTermination(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Worker pool did not stop");
            }
        }
    }
}
