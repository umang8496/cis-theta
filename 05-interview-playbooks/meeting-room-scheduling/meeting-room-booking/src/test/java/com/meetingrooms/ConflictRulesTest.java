package com.meetingrooms;

import com.meetingrooms.model.Booking;
import com.meetingrooms.model.BookingStatus;
import com.meetingrooms.repository.InMemoryBookingRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Invariant I1 at the repository level: the overlap rule (A4) and the O(log n)
 * neighbour check in the room schedule.
 */
class ConflictRulesTest {

    private static Instant t(String hhmm) {
        return Instant.parse("2026-12-14T" + hhmm + ":00Z");
    }

    private static Booking booking(String id, String start, String end) {
        return new Booking(id, "R-1", "E-1", 2, t(start), t(end));
    }

    /**
     * All 13 relations between two intervals (Allen's interval algebra),
     * requested interval vs. an existing booking 10:00-11:00.
     * 9 conflict; with half-open intervals the 4 others (incl. back-to-back) do not.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "equal,                    10:00, 11:00, false",
        "inside,                   10:15, 10:45, false",
        "contains,                 09:00, 12:00, false",
        "overlaps end,             10:30, 11:30, false",
        "overlaps start,           09:30, 10:30, false",
        "same start ends earlier,  10:00, 10:30, false",
        "same start ends later,    10:00, 11:30, false",
        "same end starts later,    10:30, 11:00, false",
        "same end starts earlier,  09:30, 11:00, false",
        "back-to-back before,      09:00, 10:00, true",
        "back-to-back after,       11:00, 12:00, true",
        "fully before,             08:00, 09:00, true",
        "fully after,              12:00, 13:00, true"
    })
    void allIntervalRelations(String relation, String start, String end, boolean accepted) {
        InMemoryBookingRepository repo = new InMemoryBookingRepository();
        assertTrue(repo.addIfNoConflict(booking("existing", "10:00", "11:00")));

        assertEquals(accepted, repo.addIfNoConflict(booking("new", start, end)), relation);

        // overlaps() must be symmetric: A overlaps B exactly when B overlaps A.
        Booking existing = booking("x", "10:00", "11:00");
        Booking requested = booking("y", start, end);
        assertEquals(existing.overlaps(t(start), t(end)),
                     requested.overlaps(t("10:00"), t("11:00")), relation + " (symmetry)");
    }

    @Test
    void neighbourCheckWorksAcrossManyBookings() {
        InMemoryBookingRepository repo = new InMemoryBookingRepository();
        assertTrue(repo.addIfNoConflict(booking("a", "08:00", "09:00")));
        assertTrue(repo.addIfNoConflict(booking("b", "10:00", "11:00")));
        assertTrue(repo.addIfNoConflict(booking("c", "13:00", "14:00")));

        assertFalse(repo.addIfNoConflict(booking("spans-b-and-c", "10:30", "13:30")));
        assertFalse(repo.addIfNoConflict(booking("contains-all", "07:00", "15:00")));
        assertTrue(repo.addIfNoConflict(booking("gap-1", "09:00", "10:00")));   // exactly fills a gap
        assertTrue(repo.addIfNoConflict(booking("gap-2", "11:00", "13:00")));   // exactly fills a gap
        assertFalse(repo.addIfNoConflict(booking("now-full", "08:30", "08:45")));
    }

    @Test
    void differentRoomsNeverConflict() {
        InMemoryBookingRepository repo = new InMemoryBookingRepository();
        assertTrue(repo.addIfNoConflict(new Booking("a", "R-1", "E-1", 2, t("10:00"), t("11:00"))));
        assertTrue(repo.addIfNoConflict(new Booking("b", "R-2", "E-1", 2, t("10:00"), t("11:00"))));
    }

    @Test
    void cancelFreesTheSlot() {
        InMemoryBookingRepository repo = new InMemoryBookingRepository();
        Booking b = booking("a", "10:00", "11:00");
        repo.addIfNoConflict(b);

        assertTrue(repo.cancel("a"));
        assertEquals(BookingStatus.CANCELLED, b.getStatus());
        assertTrue(repo.isFree("R-1", t("10:00"), t("11:00")));
        assertTrue(repo.addIfNoConflict(booking("b", "10:00", "11:00")));
    }

    /** Regression for the remove(key) bug: a stale cancel must not evict a newer booking (I2, I4). */
    @Test
    void staleCancelDoesNotEvictNewerBookingWithSameStart() {
        InMemoryBookingRepository repo = new InMemoryBookingRepository();
        repo.addIfNoConflict(booking("old", "10:00", "11:00"));
        assertTrue(repo.cancel("old"));
        Booking newer = booking("new", "10:00", "11:00");
        assertTrue(repo.addIfNoConflict(newer));

        assertFalse(repo.cancel("old"));                                   // duplicate cancel: no-op
        assertFalse(repo.isFree("R-1", t("10:00"), t("11:00")));           // newer still holds the slot
        assertSame(newer, repo.findByRoom("R-1", Instant.EPOCH).get(0));
    }
}
