package com.meetingrooms;

import com.meetingrooms.exception.BookingException;
import com.meetingrooms.exception.RoomUnavailableException;
import com.meetingrooms.model.Booking;
import com.meetingrooms.support.BookingTestFixture;
import org.junit.jupiter.api.RepeatedTest;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Invariant I1 under contention. Repeated because races are intermittent:
 * a single green run proves little.
 */
class ConcurrencyTest extends BookingTestFixture {

    private static final int THREADS = 16;

    /** Runs all tasks at the same instant (latch) and returns their results. */
    private <T> List<T> runTogether(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get(10, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    @RepeatedTest(20)
    void exactlyOneOfManyIdenticalRequestsWins() throws Exception {
        List<Callable<Boolean>> tasks = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            tasks.add(() -> {
                try {
                    service.book(req(alice, "10:00", "11:00", 2));
                    return true;
                } catch (RoomUnavailableException e) {
                    return false;
                }
            });
        }
        long wins = runTogether(tasks).stream().filter(Boolean::booleanValue).count();

        assertEquals(1, wins);
        assertEquals(1, bookingRepo.findByRoom(roomId, t("00:00")).size());
    }

    /** Partially overlapping requests: whatever wins, the stored schedule must have no overlaps. */
    @RepeatedTest(20)
    void overlappingRequestsNeverProduceOverlaps() throws Exception {
        List<Callable<Boolean>> tasks = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            int startMin = 9 * 60 + i * 15;                 // 09:00, 09:15, 09:30, ...
            String start = String.format("%02d:%02d", startMin / 60, startMin % 60);
            String end = String.format("%02d:%02d", (startMin + 45) / 60, (startMin + 45) % 60);
            tasks.add(() -> {
                try {
                    service.book(req(alice, start, end, 2));
                    return true;
                } catch (RoomUnavailableException e) {
                    return false;
                }
            });
        }
        long wins = runTogether(tasks).stream().filter(Boolean::booleanValue).count();

        assertTrue(wins >= 1);
        assertEquals(wins, bookingRepo.findByRoom(roomId, t("00:00")).size());
        assertNoOverlaps(roomId);
    }

    /** Different rooms use different locks: all succeed. */
    @RepeatedTest(10)
    void differentRoomsDoNotBlockEachOther() throws Exception {
        List<String> rooms = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            rooms.add(admin.addRoom(floor.getFloorId(), 4, Set.of()).getRoomId());
        }
        List<Callable<Booking>> tasks = new ArrayList<>();
        for (String r : rooms) {
            tasks.add(() -> service.book(req(r, alice, "10:00", "11:00", 2)));
        }
        assertEquals(THREADS, runTogether(tasks).size());
        assertEquals(THREADS, admin.getBookingsForEmployee(alice, t("00:00")).size());
    }

    /** Concurrent cancel of the same booking: exactly one cancel takes effect (I4). */
    @RepeatedTest(20)
    void exactlyOneConcurrentCancelSucceeds() throws Exception {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        List<Callable<Boolean>> tasks = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            tasks.add(() -> {
                try {
                    service.cancel(b.getBookingId(), alice);
                    return true;
                } catch (BookingException e) {
                    return false;
                }
            });
        }
        long successes = runTogether(tasks).stream().filter(Boolean::booleanValue).count();
        assertEquals(1, successes);
    }

    /** Book and cancel churn on one slot: at most one confirmed booking at any time. */
    @RepeatedTest(10)
    void bookCancelChurnKeepsInvariant() throws Exception {
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            String organizer = (i % 2 == 0) ? alice : bob;
            tasks.add(() -> {
                int ok = 0;
                for (int k = 0; k < 50; k++) {
                    try {
                        Booking b = service.book(req(organizer, "10:00", "11:00", 2));
                        ok++;
                        service.cancel(b.getBookingId(), organizer);
                    } catch (RoomUnavailableException ignored) {
                        // slot held by another thread right now
                    }
                }
                return ok;
            });
        }
        int total = runTogether(tasks).stream().mapToInt(Integer::intValue).sum();

        assertTrue(total >= 1);
        assertEquals(0, bookingRepo.findByRoom(roomId, t("00:00")).size());   // every booking was cancelled
        assertNoOverlaps(roomId);
    }
}
