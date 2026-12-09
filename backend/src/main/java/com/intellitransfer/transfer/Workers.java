package com.intellitransfer.transfer;

import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;

import jakarta.annotation.PreDestroy;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration
@EnableScheduling
class Workers {
    private final Transfers transfers;
    private final Contracts contracts;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore slots = new Semaphore(4);

    Workers(Transfers transfers, Contracts contracts) {
        this.transfers = transfers;
        this.contracts = contracts;
    }

    @Scheduled(fixedDelay=1000)
    void deliveries() {
        int available = slots.availablePermits();
        for (int i=0; i<available; i++) {
            if (!slots.tryAcquire()) return;
            workers.submit(() -> {
                try { transfers.deliverOne(); }
                finally { slots.release(); }
            });
        }
    }

    @Scheduled(fixedDelay=30000)
    void pull() {
        contracts.due().forEach(transfers::scheduledPull);
    }

    @Scheduled(fixedDelay=60000)
    void maintenance() {
        transfers.maintain();
    }

    @PreDestroy
    void stop() { workers.close(); }
}
