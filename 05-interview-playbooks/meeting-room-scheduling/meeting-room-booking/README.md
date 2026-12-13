# Meeting Room Booking System

In-memory, thread-safe meeting room booking in Java 17: domain model, repositories, services, exceptions and JUnit 5 tests.  
No controllers or APIs.

## Run

```text
mvn test
```

Requires Java 17+ and Maven 3.9+.

## Key points

- Bookings are half-open intervals `[start, end)`; a conflict is `s2 < e1 && s1 < e2` on the same room.
- No double booking: `InMemoryBookingRepository.addIfNoConflict` checks and inserts under one per-room lock.
- Conflict check is O(log n) using a per-room `TreeMap` of confirmed bookings.
- All business failures extend `BookingException`.

---
