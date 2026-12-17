package dev.bankdemo.service;

import dev.bankdemo.model.Request;
import dev.bankdemo.model.Result;
import dev.bankdemo.repository.JdbcTransactionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Scheduled background job that resolves or marks FAILED any transaction stuck in PENDING past the threshold. */
public final class PendingTransactionCleanupJob implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(PendingTransactionCleanupJob.class);

    private final JdbcTransactionRepository repository;
    private final TransactionService service;
    private final Duration staleThreshold;
    private final ScheduledExecutorService scheduler;

    public PendingTransactionCleanupJob(JdbcTransactionRepository repository, TransactionService service) {
        this(repository, service, Duration.ofMinutes(1));
    }

    public PendingTransactionCleanupJob(JdbcTransactionRepository repository,
                                        TransactionService service,
                                        Duration staleThreshold) {
        this.repository = repository;
        this.service = service;
        this.staleThreshold = staleThreshold;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "bank-pending-cleanup");
            thread.setDaemon(true);
            return thread;
        });
    }

    public void start() {
        scheduler.scheduleWithFixedDelay(this::runOnce, 30, 30, TimeUnit.SECONDS);
    }

    public int runOnce() {
        int handled = 0;
        try {
            List<Request> stuck = repository.findStuckPending(staleThreshold);
            for (Request req : stuck) {
                try {
                    Result res = service.process(req);
                    if (res.outcome() == Result.Outcome.UNRESOLVED) {
                        repository.markStuckFailed(req.id(), "PENDING_TIMEOUT");
                    }
                    handled++;
                } catch (Exception ex) {
                    LOG.error("Failed to clean up stuck PENDING transaction tx_id={}", req.id(), ex);
                    try {
                        repository.markStuckFailed(req.id(), "PENDING_CLEANUP_FAILED");
                        handled++;
                    } catch (Exception inner) {
                        LOG.error("Could not mark stuck transaction FAILED tx_id={}", req.id(), inner);
                    }
                }
            }
            if (handled > 0) {
                LOG.info("Pending cleanup processed {} stale transaction(s)", handled);
            }
        } catch (Exception e) {
            LOG.error("Pending transaction cleanup sweep failed", e);
        }
        return handled;
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
