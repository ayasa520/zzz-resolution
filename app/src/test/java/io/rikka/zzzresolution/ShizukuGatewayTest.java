package io.rikka.zzzresolution;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.Assert.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class ShizukuGatewayTest {
    private static <T> CompletableFuture<T> unexpected() {
        throw new AssertionError("unexpected connection attempt");
    }

    @Test public void fastConnectionSkipsRecovery() throws Exception {
        assertEquals("first", ShizukuGateway.connect(completedFuture("first"),
                ShizukuGatewayTest::unexpected, ShizukuGatewayTest::unexpected, 0, 0, 0));
    }

    @Test public void originalConnectedDuringWakeSkipsRetry() throws Exception {
        CompletableFuture<String> first = new CompletableFuture<>();
        assertEquals("first", ShizukuGateway.connect(first, () -> {
            first.complete("first");
            return new CompletableFuture<>();
        }, ShizukuGatewayTest::unexpected, 0, 0, 0));
    }

    @Test public void managerReadyAllowsFreshBinding() throws Exception {
        assertEquals("retry", ShizukuGateway.connect(new CompletableFuture<>(),
                () -> completedFuture(null), () -> completedFuture("retry"), 0, 0, 0));
    }

    @Test public void lateOriginalCanStillWinAfterRebind() throws Exception {
        CompletableFuture<String> first = new CompletableFuture<>();
        assertEquals("first", ShizukuGateway.connect(first, () -> completedFuture(null), () -> {
            first.complete("first");
            return new CompletableFuture<>();
        }, 0, 0, 0));
    }

    @Test public void managerWithoutWakeReplyStillGetsOneRetry() throws Exception {
        assertEquals("retry", ShizukuGateway.connect(new CompletableFuture<>(),
                CompletableFuture::new, () -> completedFuture("retry"), 0, 0, 0));
    }

    @Test public void persistentBlockTimesOutAfterOneWakeAndOneRetry() {
        AtomicInteger attempts = new AtomicInteger();
        assertThrows(TimeoutException.class, () -> ShizukuGateway.connect(new CompletableFuture<>(), () -> {
            assertEquals(1, attempts.incrementAndGet());
            return new CompletableFuture<>();
        }, () -> {
            assertEquals(2, attempts.incrementAndGet());
            return new CompletableFuture<>();
        }, 0, 0, 0));
        assertEquals(2, attempts.get());
    }

    @Test public void explicitDisconnectionDoesNotTriggerRecovery() {
        CompletableFuture<String> first = new CompletableFuture<>();
        Exception disconnected = new Exception("disconnected");
        first.completeExceptionally(disconnected);
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> ShizukuGateway.connect(first, ShizukuGatewayTest::unexpected,
                        ShizukuGatewayTest::unexpected, 0, 0, 0));
        assertSame(disconnected, failure.getCause());
    }

    @Test public void revokedPermissionStopsRetry() {
        assertThrows(SecurityException.class, () -> ShizukuGateway.connect(new CompletableFuture<>(),
                () -> { throw new SecurityException("denied"); }, ShizukuGatewayTest::unexpected, 0, 0, 0));
    }
}
