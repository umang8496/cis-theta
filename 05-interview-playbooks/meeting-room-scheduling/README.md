<!-- markdownlint-disable MD001 -->
<!-- markdownlint-disable MD024 -->
<!-- markdownlint-disable MD025 -->
<!-- markdownlint-disable MD026 -->
<!-- markdownlint-disable MD029 -->
<!-- markdownlint-disable MD033 -->
<!-- markdownlint-disable MD036 -->
<!-- markdownlint-disable MD040 -->
<!-- markdownlint-disable MD056 -->
<!-- markdownlint-disable MD060 -->

# Meeting Room Booking System: Design and Implementation

A complete, in-memory, thread-safe implementation of a meeting room booking system in Java 17, with repositories, services, an exception model and unit tests.  
Controllers and APIs are deliberately left out.

**Run:** `mvn test` (Java 17+, Maven 3.9+, JUnit 5).

---

## 1. Requirements

### 1.1 Functional

| #   | Requirement                                                                 |
| --- | --------------------------------------------------------------------------- |
| F1  | Add buildings (with address), floors in a building, rooms on a floor        |
| F2  | A room has a capacity and a set of amenities                                |
| F3  | Register employees                                                          |
| F4  | Search available rooms for a time window, attendees, building and amenities |
| F5  | Book a room for a time window                                               |
| F6  | Cancel a booking                                                            |
| F7  | View bookings for a room and for an employee                                |
| F8  | Mark a building, floor or room operational or non-operational               |
| F9  | Never allow two overlapping bookings of the same room                       |

### 1.2 Non-functional

| #   | Requirement                                                             |
| --- | ----------------------------------------------------------------------- |
| N1  | Thread-safe: concurrent bookings of the same slot must not both succeed |
| N2  | Bookings of different rooms must not block each other                   |
| N3  | Conflict check in O(log n) per room                                     |
| N4  | Every business failure is reported with a typed exception               |
| N5  | Deterministic and testable: current time comes from an injected `Clock` |

---

## 2. Scope

| In scope                              | Out of scope                                         |
| ------------------------------------- | ---------------------------------------------------- |
| Domain model, repositories, services  | Controllers, REST APIs, UI                           |
| In-memory persistence                 | Databases, durable storage                           |
| Exception hierarchy and validation    | Authentication; authorization of admin operations    |
| Concurrency safety within one process | Distributed locking across processes                 |
| Unit and concurrency tests            | Recurring meetings, notifications, waitlists         |
| Single-instant times (UTC `Instant`)  | Per-building time zones and business hours           |
| Operational toggles for every level   | Removing resources (non-operational covers the need) |

---

## 3. Assumptions

| #   | Assumption                                                                                              |
| --- | ------------------------------------------------------------------------------------------------------- |
| A1  | Any employee can book any operational room                                                              |
| A2  | Only the organizer can cancel a booking; there are no overrides                                         |
| A3  | Admin views are read-only: bookings by room and by employee                                             |
| A4  | Bookings are half-open intervals `[start, end)`. Conflict on the same room: `s2 < e1 && s1 < e2`        |
| A5  | Concurrent booking attempts must be safe; exactly one of several conflicting requests can succeed       |
| A6  | Validation: `start < end`; `start` not before now; `0 < attendees <= capacity`; required fields present |
| A7  | A meeting cannot be cancelled once it has started (`now >= start`)                                      |
| A8  | Disabling a room, floor or building blocks new bookings only; existing bookings are kept                |
| A9  | Views return only CONFIRMED bookings that end after the `from` instant                                  |

### 3.1 The conflict rule (A4)

Two half-open intervals `[s1, e1)` and `[s2, e2)` do **not** overlap when one ends at or before the other starts:

```
noOverlap = e1 <= s2  OR  e2 <= s1
```

Negating it (De Morgan's law) gives the single overlap condition used everywhere in the code:

```
overlap   = s2 < e1  AND  s1 < e2
```

Against an existing booking 10:00-11:00, all 13 possible relations (Allen's interval algebra):

| Relation of request to existing | Example     | Conflict |
| ------------------------------- | ----------- | -------- |
| Equal                           | 10:00-11:00 | Yes      |
| Inside                          | 10:15-10:45 | Yes      |
| Contains                        | 09:00-12:00 | Yes      |
| Overlaps end                    | 10:30-11:30 | Yes      |
| Overlaps start                  | 09:30-10:30 | Yes      |
| Same start, ends earlier        | 10:00-10:30 | Yes      |
| Same start, ends later          | 10:00-11:30 | Yes      |
| Same end, starts later          | 10:30-11:00 | Yes      |
| Same end, starts earlier        | 09:30-11:00 | Yes      |
| Back-to-back before             | 09:00-10:00 | No       |
| Back-to-back after              | 11:00-12:00 | No       |
| Fully before                    | 08:00-09:00 | No       |
| Fully after                     | 12:00-13:00 | No       |

This table is the parameterized test `ConflictRulesTest.allIntervalRelations`.

---

## 4. Invariants

These are the properties the system guarantees at all times. Each one names where it is enforced and which tests prove it.

| #   | Invariant                                                                        | Enforced in                                        | Proven by                                                   |
| --- | -------------------------------------------------------------------------------- | -------------------------------------------------- | ----------------------------------------------------------- |
| I1  | No two CONFIRMED bookings of the same room overlap                               | `InMemoryBookingRepository.addIfNoConflict`        | `ConflictRulesTest`, `ConcurrencyTest`                      |
| I2  | A room's schedule (`TreeMap`) holds exactly that room's CONFIRMED bookings       | `addIfNoConflict`, `cancel` in the repository      | `ConflictRulesTest.cancelFreesTheSlot`, stale-cancel tests  |
| I3  | Every booking has one existing organizer and a valid window within room capacity | `BookingServiceImpl.book`                          | `BookTest`                                                  |
| I4  | Status changes only CONFIRMED -> CANCELLED, at most once                         | `InMemoryBookingRepository.cancel` (under lock)    | `CancelTest.secondCancelIsRejected`, concurrent cancel test |
| I5  | Only the organizer can cancel, and only before the meeting starts                | `BookingServiceImpl.cancel`                        | `CancelTest`                                                |
| I6  | A room is bookable only if room, floor and building are all operational          | `BookingServiceImpl.isBookable` (computed on read) | `BookTest` operational tests, `SearchTest`                  |
| I7  | The indexes `byId`, `byRoom`, `byEmployee` are updated together                  | `addIfNoConflict` (single locked section)          | `AdminServiceTest` view tests, `ConcurrencyTest`            |
| I8  | Floor numbers are unique within a building                                       | `AdminServiceImpl.addFloor` (`synchronized`)       | `AdminServiceTest.floorNumberIsUniquePerBuilding`           |

### 4.1 How I1 is implemented

**Atomic check-and-insert.** The only way to store a booking is `BookingRepository.addIfNoConflict`. It takes the room's lock, checks for a conflict, and inserts, all within one lock acquisition. No thread can observe the slot as free between another thread's check and its insert, so the classic check-then-act race is impossible.

**One lock per room.** Locks live in a `ConcurrentHashMap<roomId, ReentrantLock>` created with `computeIfAbsent`, which is atomic, so every thread gets the same lock object for a given room. Different rooms have different locks, so bookings of different rooms proceed in parallel (N2).

**O(log n) conflict check.** Each room has a `TreeMap<start, Booking>` holding only CONFIRMED bookings (I2). Because of I1, those bookings never overlap each other, so sorting them by start also sorts them by end. Only two of them can possibly overlap a new interval `[s, e)`:

1. **floor entry**: the latest booking starting at or before `s`. Every earlier booking ends no later than this one starts, so if this one does not extend past `s`, no earlier one does.
2. **ceiling entry**: the earliest booking starting at or after `s`. Every later booking starts no earlier than this one, so if this one starts at or after `e`, every later one does too.

Two `TreeMap` lookups, each O(log n), decide the conflict.

```mermaid
sequenceDiagram
    participant A as Thread A
    participant B as Thread B
    participant S as BookingServiceImpl
    participant R as InMemoryBookingRepository
    A->>S: book(R-1, 10:00-11:00)
    B->>S: book(R-1, 10:00-11:00)
    S->>R: addIfNoConflict(booking A)
    Note over R: lock(R-1) acquired by A
    S->>R: addIfNoConflict(booking B)
    Note over R: B waits for lock(R-1)
    R->>R: no conflict, insert A into byRoom, byId, byEmployee
    Note over R: unlock(R-1)
    R-->>S: true, return Booking A
    Note over R: lock(R-1) acquired by B
    R->>R: conflict found, A is stored
    Note over R: unlock(R-1)
    R-->>S: false, throw RoomUnavailableException
```

### 4.2 How I2 and I4 are implemented (cancel)

`InMemoryBookingRepository.cancel` takes the room's lock, then:

1. **Status guard (I4).** If the booking is already CANCELLED, return `false`. A duplicate, retried or concurrent cancel is a no-op. This is the primary protection.
2. Mark the booking CANCELLED.
3. **`remove(start, booking)`, not `remove(start)` (I2, defence in depth).** After a cancel, a new booking may legitimately take the same start key. Removing by key alone could evict that newer booking and silently reopen its slot. Removing by key and value only removes this exact booking.

The service turns a `false` result into a `ValidationException("already cancelled")`.

### 4.3 How I6 is implemented (operational cascade)

Each level stores its own `operational` flag (`volatile`, so admin changes are visible to booking threads immediately). Flags are never copied down to children. `isBookable(room)` checks room, floor and building on every search and book. Switching a building off and on again restores exactly the previous state of every room.

**Accepted race:** an admin may disable a room just after `book()` checked `isBookable` and before the insert. The booking then succeeds. This matches A8 (disabling never affects existing bookings) and is accepted.

---

## 5. Domain Model

| Entity           | Key fields                                                                  | Notes                                                 |
| ---------------- | --------------------------------------------------------------------------- | ----------------------------------------------------- |
| `Building`       | `buildingId`, `address`, `operational`, `floors`                            | Root of the hierarchy                                 |
| `Floor`          | `floorId`, `buildingId`, `number`, `operational`, `rooms`                   | `number` unique per building (I8)                     |
| `Room`           | `roomId`, `floorId`, `capacity`, `amenities`, `operational`                 | No `isBooked` field: availability is per interval     |
| `Employee`       | `employeeId`, `name`, `role`                                                | Immutable                                             |
| `Booking`        | `bookingId`, `roomId`, `organizerId`, `attendees`, `start`, `end`, `status` | All final except `volatile status`; owns `overlaps()` |
| `BookingStatus`  | `CONFIRMED`, `CANCELLED`                                                    | "Ongoing" and "completed" are derived from the clock  |
| `BookingRequest` | `roomId`, `organizerId`, `attendees`, `start`, `end`                        | Input DTO, never stored                               |
| `SearchCriteria` | `start`, `end`, `attendees`, `buildingId`, `amenities`                      | Input DTO; null building = any, empty amenities = any |

```mermaid
classDiagram
    class Building {
        String buildingId
        String address
        boolean operational
    }
    class Floor {
        String floorId
        String buildingId
        int number
        boolean operational
    }
    class Room {
        String roomId
        String floorId
        int capacity
        Set~Amenity~ amenities
        boolean operational
    }
    class Employee {
        String employeeId
        String name
        Role role
    }
    class Booking {
        String bookingId
        String roomId
        String organizerId
        int attendees
        Instant start
        Instant end
        BookingStatus status
        overlaps(start, end) boolean
    }
    Building "1" --> "*" Floor : floors
    Floor "1" --> "*" Room : rooms
    Booking "*" --> "1" Room : roomId
    Booking "*" --> "1" Employee : organizerId
```

Rooms and employees do **not** hold lists of bookings. The booking repository is the single source of truth, with indexes by room and by employee.

---

## 6. Storage Design

| Repository                   | Structure                                                                    | Purpose                             |
| ---------------------------- | ---------------------------------------------------------------------------- | ----------------------------------- |
| `InMemoryBookingRepository`  | `byId: ConcurrentHashMap<bookingId, Booking>`                                | Source of truth, all statuses       |
|                              | `byRoom: ConcurrentHashMap<roomId, TreeMap<start, Booking>>`                 | Room schedule, CONFIRMED only (I2)  |
|                              | `byEmployee: ConcurrentHashMap<employeeId, CopyOnWriteArrayList<bookingId>>` | Employee view index                 |
|                              | `roomLocks: ConcurrentHashMap<roomId, ReentrantLock>`                        | One lock per room                   |
| `InMemoryResourceRepository` | `ConcurrentHashMap` per type, keyed by ID                                    | Buildings, floors, rooms, employees |

**Thread-safety notes**

| Structure            | Why it is safe                                                                                   |
| -------------------- | ------------------------------------------------------------------------------------------------ |
| Room `TreeMap`       | Not thread-safe itself, so every read and write happens under the room lock, including `isFree`  |
| `byEmployee` lists   | One employee can book two rooms at once under different room locks, so the list is copy-on-write |
| `Booking`            | All fields final except `status`, which is `volatile` and changed only under the room lock       |
| Operational flags    | `volatile`, so an admin change is visible to booking threads at once                             |
| Floor and room lists | Copy-on-write: rarely written, often read                                                        |

---

## 7. Interfaces and Exception Model

### 7.1 Services

| Service          | Method                                                              | Returns         |
| ---------------- | ------------------------------------------------------------------- | --------------- |
| `AdminService`   | `addBuilding(address)`                                              | `Building`      |
|                  | `addFloor(buildingId, number)`                                      | `Floor`         |
|                  | `addRoom(floorId, capacity, amenities)`                             | `Room`          |
|                  | `addEmployee(name, role)`                                           | `Employee`      |
|                  | `setBuildingOperational / setFloorOperational / setRoomOperational` | `void`          |
|                  | `getBookingsForRoom(roomId, from)`                                  | `List<Booking>` |
|                  | `getBookingsForEmployee(employeeId, from)`                          | `List<Booking>` |
| `BookingService` | `search(SearchCriteria)`                                            | `List<Room>`    |
|                  | `book(BookingRequest)`                                              | `Booking`       |
|                  | `cancel(bookingId, requesterId)`                                    | `void`          |

### 7.2 Exceptions

All business failures extend the unchecked `BookingException`, so a future API layer can catch one type and map each subclass to a response.

| Exception                  | Thrown when                                                                                        | Typical HTTP mapping (future) |
| -------------------------- | -------------------------------------------------------------------------------------------------- | ----------------------------- |
| `ValidationException`      | Bad window, attendees, capacity, blank fields, duplicate floor, already cancelled, already started | 400 / 409                     |
| `NotFoundException`        | Unknown building, floor, room, employee or booking                                                 | 404                           |
| `RoomUnavailableException` | Slot conflict, or room/floor/building non-operational                                              | 409                           |
| `UnauthorizedException`    | A non-organizer tries to cancel                                                                    | 403                           |

### 7.3 Order of checks in `book()`

Cheap, lock-free checks run first so the locked section stays short.

```mermaid
flowchart TD
    A["book(request)"] --> B{"request and fields present?"}
    B -- no --> X1["ValidationException"]
    B -- yes --> C{"start before end, start not in past, attendees positive?"}
    C -- no --> X1
    C -- yes --> D{"room and organizer exist?"}
    D -- no --> X2["NotFoundException"]
    D -- yes --> E{"room, floor, building operational?"}
    E -- no --> X3["RoomUnavailableException"]
    E -- yes --> F{"attendees within capacity?"}
    F -- no --> X1
    F -- yes --> G["addIfNoConflict under room lock"]
    G -- conflict --> X3
    G -- stored --> H["return Booking"]
```

### 7.4 Search behaviour

| Decision                          | Reason                                                                       |
| --------------------------------- | ---------------------------------------------------------------------------- |
| Lock-free filters before `isFree` | Fewer lock acquisitions                                                      |
| Sorted by capacity, then room ID  | Best fit first; deterministic order                                          |
| Unknown `buildingId` throws       | An empty list would hide a typo                                              |
| Results are advisory              | A room can be taken between search and book; `book` re-checks under the lock |

---

## 8. Project Layout

```
meeting-room-booking/
|-- pom.xml
`-- src/
    |-- main/java/com/meetingrooms/
    |   |-- model/        Amenity, Role, BookingStatus, Building, Floor, Room, Employee, Booking
    |   |-- dto/          BookingRequest, SearchCriteria
    |   |-- exception/    BookingException, NotFoundException, ValidationException,
    |   |                 RoomUnavailableException, UnauthorizedException
    |   |-- repository/   BookingRepository, InMemoryBookingRepository,
    |   |                 ResourceRepository, InMemoryResourceRepository
    |   `-- service/      AdminService, AdminServiceImpl, BookingService, BookingServiceImpl
    `-- test/java/com/meetingrooms/
        |-- support/      BookingTestFixture, MutableClock
        |-- ConflictRulesTest, BookTest, CancelTest, SearchTest,
        `-- AdminServiceTest, ConcurrencyTest
```

---

## 9. Source Code

### 9.0 Build file

**`pom.xml`**

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>com.meetingrooms</groupId>
    <artifactId>meeting-room-booking</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <maven.compiler.release>17</maven.compiler.release>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <junit.version>5.10.2</junit.version>
    </properties>

    <dependencies>
        <dependency>
            <groupId>org.junit.jupiter</groupId>
            <artifactId>junit-jupiter</artifactId>
            <version>${junit.version}</version>
            <scope>test</scope>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-surefire-plugin</artifactId>
                <version>3.2.5</version>
            </plugin>
        </plugins>
    </build>
</project>
```

### 9.1 Model

**`Amenity.java`**

```java
package com.meetingrooms.model;

/** Facilities a room can offer. Search filters on these. */
public enum Amenity {
    PROJECTOR,
    WHITEBOARD,
    VIDEO_CONF,
    TV
}
```

**`Role.java`**

```java
package com.meetingrooms.model;

/**
 * Role of an employee. Stored so admin authorization can be added later;
 * authorization itself is out of scope (see doc, Scope).
 */
public enum Role {
    EMPLOYEE,
    ADMIN
}
```

**`BookingStatus.java`**

```java
package com.meetingrooms.model;

/**
 * Persisted lifecycle of a booking.
 *
 * <p>Only two states are stored. "Ongoing" and "completed" depend on the clock,
 * so they are derived from start/end and the current time, never stored.
 *
 * <p>Allowed transition: CONFIRMED -> CANCELLED, exactly once (invariant I4).
 */
public enum BookingStatus {
    CONFIRMED,
    CANCELLED
}
```

**`Employee.java`**

```java
package com.meetingrooms.model;

import java.util.Objects;

/** A person who can organize bookings. Immutable. */
public final class Employee {
    private final String employeeId;
    private final String name;
    private final Role role;

    public Employee(String employeeId, String name, Role role) {
        this.employeeId = Objects.requireNonNull(employeeId);
        this.name = Objects.requireNonNull(name);
        this.role = Objects.requireNonNull(role);
    }

    public String getEmployeeId() { return employeeId; }
    public String getName()       { return name; }
    public Role getRole()         { return role; }
}
```

**`Room.java`**

```java
package com.meetingrooms.model;

import java.util.Objects;
import java.util.Set;

/**
 * Smallest bookable resource.
 *
 * <p>Deliberately has NO "isBooked" or "bookedBy" field: a room is booked per
 * time interval, not as a whole, so availability is always derived from the
 * room's bookings for a given window.
 */
public final class Room {
    private final String roomId;
    private final String floorId;
    private final int capacity;
    private final Set<Amenity> amenities;     // immutable copy

    /** volatile: an admin toggle must be visible to booking threads at once. */
    private volatile boolean operational = true;

    public Room(String roomId, String floorId, int capacity, Set<Amenity> amenities) {
        this.roomId = Objects.requireNonNull(roomId);
        this.floorId = Objects.requireNonNull(floorId);
        this.capacity = capacity;
        this.amenities = Set.copyOf(amenities);
    }

    public String getRoomId()          { return roomId; }
    public String getFloorId()         { return floorId; }
    public int getCapacity()           { return capacity; }
    public Set<Amenity> getAmenities() { return amenities; }
    public boolean isOperational()     { return operational; }

    public void setOperational(boolean operational) { this.operational = operational; }
}
```

**`Floor.java`**

```java
package com.meetingrooms.model;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/** A floor inside a building; holds its rooms. */
public final class Floor {
    private final String floorId;
    private final String buildingId;
    private final int number;
    private volatile boolean operational = true;

    /** Copy-on-write: rooms are added rarely and read often (search). */
    private final List<Room> rooms = new CopyOnWriteArrayList<>();

    public Floor(String floorId, String buildingId, int number) {
        this.floorId = Objects.requireNonNull(floorId);
        this.buildingId = Objects.requireNonNull(buildingId);
        this.number = number;
    }

    public String getFloorId()     { return floorId; }
    public String getBuildingId()  { return buildingId; }
    public int getNumber()         { return number; }
    public boolean isOperational() { return operational; }
    public List<Room> getRooms()   { return Collections.unmodifiableList(rooms); }

    public void setOperational(boolean operational) { this.operational = operational; }
    public void addRoom(Room room)                  { rooms.add(room); }
}
```

**`Building.java`**

```java
package com.meetingrooms.model;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/** Top of the resource hierarchy: Building -> Floor -> Room. */
public final class Building {
    private final String buildingId;
    private final String address;
    private volatile boolean operational = true;
    private final List<Floor> floors = new CopyOnWriteArrayList<>();

    public Building(String buildingId, String address) {
        this.buildingId = Objects.requireNonNull(buildingId);
        this.address = Objects.requireNonNull(address);
    }

    public String getBuildingId()  { return buildingId; }
    public String getAddress()     { return address; }
    public boolean isOperational() { return operational; }
    public List<Floor> getFloors() { return Collections.unmodifiableList(floors); }

    public void setOperational(boolean operational) { this.operational = operational; }
    public void addFloor(Floor floor)               { floors.add(floor); }
}
```

**`Booking.java`**

```java
package com.meetingrooms.model;

import java.time.Instant;
import java.util.Objects;

/**
 * A reservation of one room by one organizer for a half-open interval [start, end).
 *
 * <p>All fields except {@code status} are final, so a booking can be read safely
 * from any thread. {@code status} is volatile and only ever changes
 * CONFIRMED -> CANCELLED, under the room's lock (see InMemoryBookingRepository).
 */
public final class Booking {
    private final String bookingId;
    private final String roomId;
    private final String organizerId;
    private final int attendees;
    private final Instant start;   // inclusive
    private final Instant end;     // exclusive
    private volatile BookingStatus status = BookingStatus.CONFIRMED;

    public Booking(String bookingId, String roomId, String organizerId,
                   int attendees, Instant start, Instant end) {
        this.bookingId = Objects.requireNonNull(bookingId);
        this.roomId = Objects.requireNonNull(roomId);
        this.organizerId = Objects.requireNonNull(organizerId);
        this.attendees = attendees;
        this.start = Objects.requireNonNull(start);
        this.end = Objects.requireNonNull(end);
    }

    /**
     * The single definition of a conflict (assumption A4).
     *
     * <p>Two half-open intervals [s1, e1) and [s2, e2) do NOT overlap when one
     * ends at or before the other starts: {@code e1 <= s2 || e2 <= s1}.
     * Negating that (De Morgan) gives the overlap condition:
     * {@code s2 < e1 && s1 < e2}.
     *
     * <p>Back-to-back meetings (one ends at T, the next starts at T) do not overlap.
     */
    public boolean overlaps(Instant otherStart, Instant otherEnd) {
        return otherStart.isBefore(end) && start.isBefore(otherEnd);
    }

    public String getBookingId()     { return bookingId; }
    public String getRoomId()        { return roomId; }
    public String getOrganizerId()   { return organizerId; }
    public int getAttendees()        { return attendees; }
    public Instant getStart()        { return start; }
    public Instant getEnd()          { return end; }
    public BookingStatus getStatus() { return status; }

    /**
     * Public only because the repository lives in another package. Must be called
     * only from BookingRepository.cancel, while holding the room's lock (invariant I4).
     */
    public void markCancelled() { this.status = BookingStatus.CANCELLED; }

    @Override
    public String toString() {
        return "Booking[" + bookingId + ", room=" + roomId + ", " + start + " -> " + end + ", " + status + "]";
    }
}
```

### 9.2 DTOs

**`BookingRequest.java`**

```java
package com.meetingrooms.dto;

import java.time.Instant;

/**
 * Input for BookingService.book(). A command object, never stored.
 * Field validation happens in the service so callers get a ValidationException
 * rather than a NullPointerException.
 */
public record BookingRequest(String roomId,
                             String organizerId,
                             int attendees,
                             Instant start,
                             Instant end) {
}
```

**`SearchCriteria.java`**

```java
package com.meetingrooms.dto;

import com.meetingrooms.model.Amenity;

import java.time.Instant;
import java.util.Set;

/**
 * Input for BookingService.search(). One criteria object instead of overloads,
 * so new filters do not require new method signatures.
 *
 * @param buildingId null means "any building"
 * @param amenities  empty means "no amenity filter"; the room must have ALL listed amenities
 */
public record SearchCriteria(Instant start,
                             Instant end,
                             int attendees,
                             String buildingId,
                             Set<Amenity> amenities) {

    public SearchCriteria {
        amenities = amenities == null ? Set.of() : Set.copyOf(amenities);
    }
}
```

### 9.3 Exceptions

**`BookingException.java`**

```java
package com.meetingrooms.exception;

/**
 * Base type for every business failure in the system.
 *
 * <p>Unchecked, so service signatures stay clean. A caller (CLI, future API layer)
 * can catch this one type and map subclasses to responses.
 */
public abstract class BookingException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    protected BookingException(String message) {
        super(message);
    }
}
```

**`NotFoundException.java`**

```java
package com.meetingrooms.exception;

/** A referenced building, floor, room, employee or booking does not exist. */
public class NotFoundException extends BookingException {
    private static final long serialVersionUID = 1L;

    public NotFoundException(String what, String id) {
        super(what + " not found: " + id);
    }
}
```

**`ValidationException.java`**

```java
package com.meetingrooms.exception;

/** Input breaks a rule: bad time window, bad capacity, duplicate floor, invalid state change. */
public class ValidationException extends BookingException {
    private static final long serialVersionUID = 1L;

    public ValidationException(String message) {
        super(message);
    }
}
```

**`RoomUnavailableException.java`**

```java
package com.meetingrooms.exception;

/** The room cannot be booked: the slot conflicts, or the room/floor/building is non-operational. */
public class RoomUnavailableException extends BookingException {
    private static final long serialVersionUID = 1L;

    public RoomUnavailableException(String message) {
        super(message);
    }
}
```

**`UnauthorizedException.java`**

```java
package com.meetingrooms.exception;

/** The caller is not allowed to perform the action (e.g. cancelling someone else's booking). */
public class UnauthorizedException extends BookingException {
    private static final long serialVersionUID = 1L;

    public UnauthorizedException(String message) {
        super(message);
    }
}
```

### 9.4 Repositories

**`BookingRepository.java`**

```java
package com.meetingrooms.repository;

import com.meetingrooms.model.Booking;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Single source of truth for bookings.
 *
 * <p>The repository owns the double-booking invariant (I1): the only way to store
 * a booking is {@link #addIfNoConflict}, which checks and inserts atomically.
 */
public interface BookingRepository {

    /**
     * Atomically: if no CONFIRMED booking of the same room overlaps {@code booking},
     * store it and return true; otherwise store nothing and return false.
     */
    boolean addIfNoConflict(Booking booking);

    /** True if no CONFIRMED booking of the room overlaps [start, end). Advisory only. */
    boolean isFree(String roomId, Instant start, Instant end);

    Optional<Booking> findById(String bookingId);

    /**
     * Cancels a CONFIRMED booking and frees its slot.
     *
     * @return true if this call cancelled it; false if it was already cancelled
     * @throws com.meetingrooms.exception.NotFoundException if the booking does not exist
     */
    boolean cancel(String bookingId);

    /** CONFIRMED bookings of the room that end after {@code from}, ordered by start. */
    List<Booking> findByRoom(String roomId, Instant from);

    /** CONFIRMED bookings organized by the employee that end after {@code from}, ordered by start. */
    List<Booking> findByOrganizer(String employeeId, Instant from);
}
```

**`InMemoryBookingRepository.java`**

```java
package com.meetingrooms.repository;

import com.meetingrooms.exception.NotFoundException;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.BookingStatus;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;

/**
 * In-memory booking store.
 *
 * <h2>Data layout</h2>
 * <pre>
 *   byId       : bookingId  -> Booking                    (source of truth, all statuses)
 *   byRoom     : roomId     -> TreeMap(start -> Booking)  (room schedule, CONFIRMED only)
 *   byEmployee : employeeId -> [bookingId]                (index, all statuses)
 *   roomLocks  : roomId     -> ReentrantLock
 * </pre>
 *
 * <h2>Invariants</h2>
 * <ul>
 *   <li><b>I1 No double booking.</b> No two CONFIRMED bookings of one room overlap.</li>
 *   <li><b>I2 Schedule = confirmed set.</b> A room's schedule holds exactly the room's
 *       CONFIRMED bookings. Because of I1 these never overlap, so ordering them by
 *       start also orders them by end, and start keys are unique.</li>
 *   <li><b>I4 One-way status.</b> CONFIRMED -> CANCELLED happens at most once.</li>
 *   <li><b>I7 Index consistency.</b> byId, byRoom and byEmployee change together.</li>
 * </ul>
 *
 * <h2>How they are enforced</h2>
 * Every read or write of a room's schedule happens while holding that room's lock.
 * The conflict check and the insert are done under the same lock acquisition, so
 * there is no window in which two threads can both see the slot as free
 * (no check-then-act race). Different rooms use different locks, so bookings of
 * different rooms never wait for each other.
 */
public class InMemoryBookingRepository implements BookingRepository {

    private final Map<String, Booking> byId = new ConcurrentHashMap<>();
    private final Map<String, TreeMap<Instant, Booking>> byRoom = new ConcurrentHashMap<>();
    // An employee can book two different rooms at the same moment; those writes run
    // under DIFFERENT room locks, so the list itself must be thread-safe.
    private final Map<String, List<String>> byEmployee = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> roomLocks = new ConcurrentHashMap<>();

    /** computeIfAbsent is atomic on ConcurrentHashMap: every thread gets the same lock per room. */
    private ReentrantLock lockFor(String roomId) {
        return roomLocks.computeIfAbsent(roomId, id -> new ReentrantLock());
    }

    @Override
    public boolean addIfNoConflict(Booking booking) {
        ReentrantLock lock = lockFor(booking.getRoomId());
        lock.lock();
        try {
            TreeMap<Instant, Booking> schedule =
                    byRoom.computeIfAbsent(booking.getRoomId(), id -> new TreeMap<>());

            // Check (I1) ...
            if (hasConflict(schedule, booking.getStart(), booking.getEnd())) {
                return false;
            }
            // ... and insert under the SAME lock acquisition, updating all indexes (I7).
            schedule.put(booking.getStart(), booking);
            byId.put(booking.getBookingId(), booking);
            byEmployee.computeIfAbsent(booking.getOrganizerId(), id -> new CopyOnWriteArrayList<>())
                      .add(booking.getBookingId());
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean isFree(String roomId, Instant start, Instant end) {
        ReentrantLock lock = lockFor(roomId);
        lock.lock();   // TreeMap is not thread-safe; even reads need the lock
        try {
            TreeMap<Instant, Booking> schedule = byRoom.get(roomId);
            return schedule == null || !hasConflict(schedule, start, end);
        } finally {
            lock.unlock();
        }
    }

    /**
     * O(log n) conflict check. Caller must hold the room's lock.
     *
     * <p>Because the schedule's bookings never overlap each other (I1, I2), only two
     * of them can possibly overlap the new interval [start, end):
     * <ol>
     *   <li><b>floor</b>: the latest booking starting at or before {@code start}.
     *       Any earlier booking ends no later than this one starts, so if this one
     *       does not reach past {@code start}, none of the earlier ones do.</li>
     *   <li><b>ceiling</b>: the earliest booking starting at or after {@code start}.
     *       Any later booking starts no earlier than this one, so if this one starts
     *       at or after {@code end}, all later ones do too.</li>
     * </ol>
     */
    private boolean hasConflict(TreeMap<Instant, Booking> schedule, Instant start, Instant end) {
        Map.Entry<Instant, Booking> floor = schedule.floorEntry(start);
        if (floor != null && floor.getValue().overlaps(start, end)) {
            return true;
        }
        Map.Entry<Instant, Booking> ceiling = schedule.ceilingEntry(start);
        return ceiling != null && ceiling.getValue().overlaps(start, end);
    }

    @Override
    public Optional<Booking> findById(String bookingId) {
        return Optional.ofNullable(byId.get(bookingId));
    }

    @Override
    public boolean cancel(String bookingId) {
        Booking booking = byId.get(bookingId);
        if (booking == null) {
            throw new NotFoundException("booking", bookingId);
        }
        ReentrantLock lock = lockFor(booking.getRoomId());
        lock.lock();
        try {
            // I4 (primary guard): a second (duplicate, retried or concurrent) cancel is a
            // no-op. Without this check, a stale cancel would reach the removal below
            // after a NEW booking had taken the same start key.
            if (booking.getStatus() == BookingStatus.CANCELLED) {
                return false;
            }
            booking.markCancelled();
            // I2 (defence in depth): remove(key, value), not remove(key). It removes the
            // entry only if it still maps to THIS booking, so even if the guard above
            // were ever bypassed, a newer booking with the same start would never be evicted.
            byRoom.get(booking.getRoomId()).remove(booking.getStart(), booking);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<Booking> findByRoom(String roomId, Instant from) {
        ReentrantLock lock = lockFor(roomId);
        lock.lock();
        try {
            TreeMap<Instant, Booking> schedule = byRoom.get(roomId);
            if (schedule == null) {
                return List.of();
            }
            // Schedule is already ordered by start; copy out while holding the lock.
            return schedule.values().stream()
                           .filter(b -> b.getEnd().isAfter(from))
                           .toList();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<Booking> findByOrganizer(String employeeId, Instant from) {
        // No room lock needed: Booking fields are final and status is volatile,
        // and the index list is copy-on-write.
        return byEmployee.getOrDefault(employeeId, List.of()).stream()
                         .map(byId::get)
                         .filter(b -> b.getStatus() == BookingStatus.CONFIRMED)
                         .filter(b -> b.getEnd().isAfter(from))
                         .sorted(Comparator.comparing(Booking::getStart))
                         .toList();
    }
}
```

**`ResourceRepository.java`**

```java
package com.meetingrooms.repository;

import com.meetingrooms.model.Building;
import com.meetingrooms.model.Employee;
import com.meetingrooms.model.Floor;
import com.meetingrooms.model.Room;

import java.util.Collection;
import java.util.Optional;

/** Storage for the resource hierarchy and employees. Pure storage, no business rules. */
public interface ResourceRepository {

    void saveBuilding(Building building);
    void saveFloor(Floor floor);
    void saveRoom(Room room);
    void saveEmployee(Employee employee);

    Optional<Building> findBuilding(String buildingId);
    Optional<Floor> findFloor(String floorId);
    Optional<Room> findRoom(String roomId);
    Optional<Employee> findEmployee(String employeeId);

    /** All rooms, in no particular order. Used by search. */
    Collection<Room> allRooms();
}
```

**`InMemoryResourceRepository.java`**

```java
package com.meetingrooms.repository;

import com.meetingrooms.model.Building;
import com.meetingrooms.model.Employee;
import com.meetingrooms.model.Floor;
import com.meetingrooms.model.Room;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Thread-safe in-memory maps keyed by ID. */
public class InMemoryResourceRepository implements ResourceRepository {

    private final Map<String, Building> buildings = new ConcurrentHashMap<>();
    private final Map<String, Floor> floors = new ConcurrentHashMap<>();
    private final Map<String, Room> rooms = new ConcurrentHashMap<>();
    private final Map<String, Employee> employees = new ConcurrentHashMap<>();

    @Override public void saveBuilding(Building b) { buildings.put(b.getBuildingId(), b); }
    @Override public void saveFloor(Floor f)       { floors.put(f.getFloorId(), f); }
    @Override public void saveRoom(Room r)         { rooms.put(r.getRoomId(), r); }
    @Override public void saveEmployee(Employee e) { employees.put(e.getEmployeeId(), e); }

    @Override public Optional<Building> findBuilding(String id) { return Optional.ofNullable(id == null ? null : buildings.get(id)); }
    @Override public Optional<Floor> findFloor(String id)       { return Optional.ofNullable(id == null ? null : floors.get(id)); }
    @Override public Optional<Room> findRoom(String id)         { return Optional.ofNullable(id == null ? null : rooms.get(id)); }
    @Override public Optional<Employee> findEmployee(String id) { return Optional.ofNullable(id == null ? null : employees.get(id)); }

    @Override public Collection<Room> allRooms() { return Collections.unmodifiableCollection(rooms.values()); }
}
```

### 9.5 Services

**`AdminService.java`**

```java
package com.meetingrooms.service;

import com.meetingrooms.model.Amenity;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.Building;
import com.meetingrooms.model.Employee;
import com.meetingrooms.model.Floor;
import com.meetingrooms.model.Role;
import com.meetingrooms.model.Room;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Set-up of the resource hierarchy and employees, operational toggles, and
 * read-only booking views (assumption A3).
 *
 * <p>Failures are reported with subclasses of BookingException.
 */
public interface AdminService {

    /** @throws com.meetingrooms.exception.ValidationException blank address */
    Building addBuilding(String address);

    /**
     * @throws com.meetingrooms.exception.NotFoundException   unknown building
     * @throws com.meetingrooms.exception.ValidationException floor number already exists in the building
     */
    Floor addFloor(String buildingId, int number);

    /**
     * @throws com.meetingrooms.exception.NotFoundException   unknown floor
     * @throws com.meetingrooms.exception.ValidationException capacity <= 0
     */
    Room addRoom(String floorId, int capacity, Set<Amenity> amenities);

    /** @throws com.meetingrooms.exception.ValidationException blank name or null role */
    Employee addEmployee(String name, Role role);

    /** @throws com.meetingrooms.exception.NotFoundException unknown building */
    void setBuildingOperational(String buildingId, boolean operational);

    /** @throws com.meetingrooms.exception.NotFoundException unknown floor */
    void setFloorOperational(String floorId, boolean operational);

    /** @throws com.meetingrooms.exception.NotFoundException unknown room */
    void setRoomOperational(String roomId, boolean operational);

    /**
     * CONFIRMED bookings of the room that end after {@code from}, ordered by start.
     * @throws com.meetingrooms.exception.NotFoundException unknown room
     */
    List<Booking> getBookingsForRoom(String roomId, Instant from);

    /**
     * CONFIRMED bookings organized by the employee that end after {@code from}, ordered by start.
     * @throws com.meetingrooms.exception.NotFoundException unknown employee
     */
    List<Booking> getBookingsForEmployee(String employeeId, Instant from);
}
```

**`BookingService.java`**

```java
package com.meetingrooms.service;

import com.meetingrooms.dto.BookingRequest;
import com.meetingrooms.dto.SearchCriteria;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.Room;

import java.util.List;

/** Employee-facing operations: search, book, cancel. */
public interface BookingService {

    /**
     * Rooms that are bookable and free for the whole window, smallest suitable room first.
     * Results are advisory: a room can be taken between search and book.
     *
     * @throws com.meetingrooms.exception.ValidationException invalid window or attendees
     * @throws com.meetingrooms.exception.NotFoundException   buildingId given but unknown
     */
    List<Room> search(SearchCriteria criteria);

    /**
     * Books the room if the slot is free, atomically.
     *
     * @throws com.meetingrooms.exception.ValidationException      invalid input or attendees over capacity
     * @throws com.meetingrooms.exception.NotFoundException        unknown room or organizer
     * @throws com.meetingrooms.exception.RoomUnavailableException slot taken, or room/floor/building non-operational
     */
    Booking book(BookingRequest request);

    /**
     * Cancels a booking. Only its organizer may cancel, and only before it starts.
     *
     * @throws com.meetingrooms.exception.NotFoundException     unknown booking
     * @throws com.meetingrooms.exception.UnauthorizedException requester is not the organizer
     * @throws com.meetingrooms.exception.ValidationException   already started, or already cancelled
     */
    void cancel(String bookingId, String requesterId);
}
```

**`AdminServiceImpl.java`**

```java
package com.meetingrooms.service;

import com.meetingrooms.exception.NotFoundException;
import com.meetingrooms.exception.ValidationException;
import com.meetingrooms.model.Amenity;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.Building;
import com.meetingrooms.model.Employee;
import com.meetingrooms.model.Floor;
import com.meetingrooms.model.Role;
import com.meetingrooms.model.Room;
import com.meetingrooms.repository.BookingRepository;
import com.meetingrooms.repository.ResourceRepository;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

public class AdminServiceImpl implements AdminService {

    private final ResourceRepository resources;
    private final BookingRepository bookings;

    /** Readable, unique IDs such as "B-1", "F-2", "R-3". AtomicLong is thread-safe. */
    private final AtomicLong sequence = new AtomicLong();

    public AdminServiceImpl(ResourceRepository resources, BookingRepository bookings) {
        this.resources = resources;
        this.bookings = bookings;
    }

    private String nextId(String prefix) {
        return prefix + "-" + sequence.incrementAndGet();
    }

    @Override
    public Building addBuilding(String address) {
        if (isBlank(address)) {
            throw new ValidationException("address is required");
        }
        Building building = new Building(nextId("B"), address);
        resources.saveBuilding(building);
        return building;
    }

    @Override
    public Floor addFloor(String buildingId, int number) {
        Building building = building(buildingId);
        // I8: floor numbers are unique per building. Check-then-add must be atomic,
        // so two admins adding the same floor number concurrently cannot both succeed.
        synchronized (building) {
            boolean exists = building.getFloors().stream().anyMatch(f -> f.getNumber() == number);
            if (exists) {
                throw new ValidationException("floor " + number + " already exists in building " + buildingId);
            }
            Floor floor = new Floor(nextId("F"), buildingId, number);
            building.addFloor(floor);
            resources.saveFloor(floor);
            return floor;
        }
    }

    @Override
    public Room addRoom(String floorId, int capacity, Set<Amenity> amenities) {
        if (capacity <= 0) {
            throw new ValidationException("capacity must be positive");
        }
        Floor floor = floor(floorId);
        Room room = new Room(nextId("R"), floorId, capacity, amenities == null ? Set.of() : amenities);
        floor.addRoom(room);
        resources.saveRoom(room);
        return room;
    }

    @Override
    public Employee addEmployee(String name, Role role) {
        if (isBlank(name)) {
            throw new ValidationException("name is required");
        }
        if (role == null) {
            throw new ValidationException("role is required");
        }
        Employee employee = new Employee(nextId("E"), name, role);
        resources.saveEmployee(employee);
        return employee;
    }

    // Operational flags are stored per level and NOT copied down to children.
    // Whether a room is bookable is computed on read (room && floor && building),
    // so switching a building off and on again restores the exact previous state.
    @Override
    public void setBuildingOperational(String buildingId, boolean operational) {
        building(buildingId).setOperational(operational);
    }

    @Override
    public void setFloorOperational(String floorId, boolean operational) {
        floor(floorId).setOperational(operational);
    }

    @Override
    public void setRoomOperational(String roomId, boolean operational) {
        room(roomId).setOperational(operational);
    }

    @Override
    public List<Booking> getBookingsForRoom(String roomId, Instant from) {
        room(roomId);                          // NotFoundException for unknown rooms
        return bookings.findByRoom(roomId, requireFrom(from));
    }

    @Override
    public List<Booking> getBookingsForEmployee(String employeeId, Instant from) {
        resources.findEmployee(employeeId)
                 .orElseThrow(() -> new NotFoundException("employee", employeeId));
        return bookings.findByOrganizer(employeeId, requireFrom(from));
    }

    // ----- lookups that translate "missing" into NotFoundException -----

    private Building building(String id) {
        return resources.findBuilding(id).orElseThrow(() -> new NotFoundException("building", id));
    }

    private Floor floor(String id) {
        return resources.findFloor(id).orElseThrow(() -> new NotFoundException("floor", id));
    }

    private Room room(String id) {
        return resources.findRoom(id).orElseThrow(() -> new NotFoundException("room", id));
    }

    private static Instant requireFrom(Instant from) {
        if (from == null) {
            throw new ValidationException("from is required");
        }
        return from;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
```

**`BookingServiceImpl.java`**

```java
package com.meetingrooms.service;

import com.meetingrooms.dto.BookingRequest;
import com.meetingrooms.dto.SearchCriteria;
import com.meetingrooms.exception.NotFoundException;
import com.meetingrooms.exception.RoomUnavailableException;
import com.meetingrooms.exception.UnauthorizedException;
import com.meetingrooms.exception.ValidationException;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.Building;
import com.meetingrooms.model.Floor;
import com.meetingrooms.model.Room;
import com.meetingrooms.repository.BookingRepository;
import com.meetingrooms.repository.ResourceRepository;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public class BookingServiceImpl implements BookingService {

    private final BookingRepository bookings;
    private final ResourceRepository resources;

    /** Injected so "now" is controllable in tests (start-in-past, cancel-after-start). */
    private final Clock clock;

    public BookingServiceImpl(BookingRepository bookings, ResourceRepository resources, Clock clock) {
        this.bookings = bookings;
        this.resources = resources;
        this.clock = clock;
    }

    @Override
    public List<Room> search(SearchCriteria criteria) {
        if (criteria == null) {
            throw new ValidationException("criteria is required");
        }
        validateWindow(criteria.start(), criteria.end(), criteria.attendees());

        String buildingId = criteria.buildingId();
        if (buildingId != null && resources.findBuilding(buildingId).isEmpty()) {
            // An unknown building is a caller error; an empty list would hide a typo.
            throw new NotFoundException("building", buildingId);
        }

        return resources.allRooms().stream()
                // Cheap, lock-free filters first ...
                .filter(r -> r.getCapacity() >= criteria.attendees())
                .filter(r -> r.getAmenities().containsAll(criteria.amenities()))
                .filter(r -> buildingId == null || buildingId.equals(buildingIdOf(r)))
                .filter(this::isBookable)
                // ... the availability check takes the room lock, so it runs last.
                .filter(r -> bookings.isFree(r.getRoomId(), criteria.start(), criteria.end()))
                // Best fit: the smallest room that fits, so big rooms stay free for big meetings.
                // Room ID breaks ties so the order is deterministic.
                .sorted(Comparator.comparingInt(Room::getCapacity).thenComparing(Room::getRoomId))
                .toList();
    }

    @Override
    public Booking book(BookingRequest request) {
        // 1. Validate input before taking any lock (keeps the locked section short).
        if (request == null) {
            throw new ValidationException("request is required");
        }
        if (request.roomId() == null || request.organizerId() == null) {
            throw new ValidationException("roomId and organizerId are required");
        }
        validateWindow(request.start(), request.end(), request.attendees());

        // 2. Resolve references (I3: every booking has exactly one existing organizer).
        Room room = resources.findRoom(request.roomId())
                .orElseThrow(() -> new NotFoundException("room", request.roomId()));
        resources.findEmployee(request.organizerId())
                .orElseThrow(() -> new NotFoundException("employee", request.organizerId()));

        // 3. Business rules that do not depend on other bookings.
        if (!isBookable(room)) {
            throw new RoomUnavailableException("room " + room.getRoomId() + " is not operational");
        }
        if (request.attendees() > room.getCapacity()) {
            throw new ValidationException("attendees (" + request.attendees()
                    + ") exceed room capacity (" + room.getCapacity() + ")");
        }

        // 4. Atomic check-and-insert (I1). The repository holds the room lock for both steps.
        Booking booking = new Booking(UUID.randomUUID().toString(), room.getRoomId(),
                request.organizerId(), request.attendees(), request.start(), request.end());
        if (!bookings.addIfNoConflict(booking)) {
            throw new RoomUnavailableException("room " + room.getRoomId()
                    + " is already booked between " + request.start() + " and " + request.end());
        }
        return booking;
    }

    @Override
    public void cancel(String bookingId, String requesterId) {
        Booking booking = bookings.findById(bookingId)
                .orElseThrow(() -> new NotFoundException("booking", bookingId));

        // I5 / A2: only the organizer may cancel.
        if (!booking.getOrganizerId().equals(requesterId)) {
            throw new UnauthorizedException("only the organizer can cancel booking " + bookingId);
        }
        // A7: a meeting that has started (or ended) cannot be cancelled.
        if (!booking.getStart().isAfter(clock.instant())) {
            throw new ValidationException("booking " + bookingId + " has already started");
        }
        // I4: the repository decides atomically whether this call performed the cancel.
        if (!bookings.cancel(bookingId)) {
            throw new ValidationException("booking " + bookingId + " is already cancelled");
        }
    }

    // ----- helpers -----

    /** Shared by search and book: A6 validation rules. */
    private void validateWindow(Instant start, Instant end, int attendees) {
        if (start == null || end == null) {
            throw new ValidationException("start and end are required");
        }
        if (!start.isBefore(end)) {
            throw new ValidationException("start must be before end");
        }
        if (start.isBefore(clock.instant())) {
            throw new ValidationException("start must not be in the past");
        }
        if (attendees <= 0) {
            throw new ValidationException("attendees must be positive");
        }
    }

    /**
     * I6: a room is bookable only if the room, its floor and its building are all
     * operational. Computed on every read instead of being copied down to rooms.
     */
    private boolean isBookable(Room room) {
        if (!room.isOperational()) {
            return false;
        }
        Optional<Floor> floor = resources.findFloor(room.getFloorId());
        if (floor.isEmpty() || !floor.get().isOperational()) {
            return false;
        }
        return resources.findBuilding(floor.get().getBuildingId())
                        .map(Building::isOperational)
                        .orElse(false);
    }

    private String buildingIdOf(Room room) {
        return resources.findFloor(room.getFloorId()).map(Floor::getBuildingId).orElse(null);
    }
}
```

---

## 10. Tests

### 10.1 Strategy

| Test class          | Focus                                                                                 | Invariants and assumptions |
| ------------------- | ------------------------------------------------------------------------------------- | -------------------------- |
| `ConflictRulesTest` | All 13 interval relations, neighbour check, cancel at repository level                | I1, I2, I4, A4             |
| `BookTest`          | Happy path, conflicts, validation, references, operational cascade                    | I1, I3, I6, A6             |
| `CancelTest`        | Organizer only, before start, exactly once, stale cancel                              | I4, I5, A2, A7             |
| `SearchTest`        | Capacity, amenities, building, availability, ordering, cascade                        | I1, I6                     |
| `AdminServiceTest`  | Set-up validation, floor uniqueness, views                                            | I7, I8, A3, A9             |
| `ConcurrencyTest`   | Identical and overlapping races, parallel rooms, concurrent cancel, book/cancel churn | I1, I4, N1, N2             |

Concurrency tests release all threads at once with a `CountDownLatch` and use `@RepeatedTest`, because a race may appear in only some runs.  
`MutableClock` fixes "now" at 08:00 on 2026-12-14 (UTC) and can be moved forward to test cancel-after-start.

### 10.2 Test support

**`MutableClock.java`**

```java
package com.meetingrooms.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** Test clock whose "now" can be moved forward, e.g. to simulate a meeting having started. */
public final class MutableClock extends Clock {
    private volatile Instant now;

    public MutableClock(Instant now) { this.now = now; }

    public void setInstant(Instant instant) { this.now = instant; }
    public void advance(Duration d)         { this.now = now.plus(d); }

    @Override public Instant instant()          { return now; }
    @Override public ZoneId getZone()           { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return this; }
}
```

**`BookingTestFixture.java`**

```java
package com.meetingrooms.support;

import com.meetingrooms.dto.BookingRequest;
import com.meetingrooms.model.Amenity;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.Building;
import com.meetingrooms.model.Floor;
import com.meetingrooms.model.Role;
import com.meetingrooms.repository.InMemoryBookingRepository;
import com.meetingrooms.repository.InMemoryResourceRepository;
import com.meetingrooms.service.AdminService;
import com.meetingrooms.service.AdminServiceImpl;
import com.meetingrooms.service.BookingService;
import com.meetingrooms.service.BookingServiceImpl;
import org.junit.jupiter.api.BeforeEach;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Shared wiring for service-level tests.
 *
 * <p>"Now" is fixed at 08:00 on 2026-12-14 (UTC). Times in tests are written as "HH:mm" on that day.
 * Default setup: one building, floor 1, one room (capacity 6, PROJECTOR), employees Alice and Bob.
 */
public abstract class BookingTestFixture {

    protected static final String DAY = "2026-12-14";

    protected MutableClock clock;
    protected InMemoryBookingRepository bookingRepo;
    protected InMemoryResourceRepository resources;
    protected AdminService admin;
    protected BookingService service;

    protected Building building;
    protected Floor floor;
    protected String roomId;
    protected String alice;
    protected String bob;

    /** Instant for "HH:mm" on the test day. */
    protected static Instant t(String hhmm) {
        return Instant.parse(DAY + "T" + hhmm + ":00Z");
    }

    @BeforeEach
    protected void setUpFixture() {
        clock = new MutableClock(t("08:00"));
        bookingRepo = new InMemoryBookingRepository();
        resources = new InMemoryResourceRepository();
        admin = new AdminServiceImpl(resources, bookingRepo);
        service = new BookingServiceImpl(bookingRepo, resources, clock);

        building = admin.addBuilding("1 Main Street");
        floor = admin.addFloor(building.getBuildingId(), 1);
        roomId = admin.addRoom(floor.getFloorId(), 6, Set.of(Amenity.PROJECTOR)).getRoomId();
        alice = admin.addEmployee("Alice", Role.EMPLOYEE).getEmployeeId();
        bob = admin.addEmployee("Bob", Role.EMPLOYEE).getEmployeeId();
    }

    /** Request for the default room. */
    protected BookingRequest req(String organizer, String start, String end, int attendees) {
        return req(roomId, organizer, start, end, attendees);
    }

    protected BookingRequest req(String room, String organizer, String start, String end, int attendees) {
        return new BookingRequest(room, organizer, attendees, t(start), t(end));
    }

    /** Checks invariant I1 directly: no two stored CONFIRMED bookings of a room overlap. */
    protected void assertNoOverlaps(String room) {
        List<Booking> confirmed = bookingRepo.findByRoom(room, Instant.EPOCH);
        for (int i = 0; i < confirmed.size(); i++) {
            for (int j = i + 1; j < confirmed.size(); j++) {
                Booking a = confirmed.get(i);
                Booking b = confirmed.get(j);
                assertFalse(a.overlaps(b.getStart(), b.getEnd()), "overlap: " + a + " and " + b);
            }
        }
    }
}
```

### 10.3 Test cases

**`ConflictRulesTest.java`**

```java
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
```

**`BookTest.java`**

```java
package com.meetingrooms;

import com.meetingrooms.dto.BookingRequest;
import com.meetingrooms.exception.NotFoundException;
import com.meetingrooms.exception.RoomUnavailableException;
import com.meetingrooms.exception.ValidationException;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.BookingStatus;
import com.meetingrooms.support.BookingTestFixture;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** BookingService.book(): happy path, conflicts, validation (A6), references (I3), operational cascade (I6). */
class BookTest extends BookingTestFixture {

    // ----- happy path and conflicts -----

    @Test
    void booksFreeRoom() {
        Booking b = service.book(req(alice, "10:00", "11:00", 4));

        assertNotNull(b.getBookingId());
        assertEquals(roomId, b.getRoomId());
        assertEquals(alice, b.getOrganizerId());
        assertEquals(4, b.getAttendees());
        assertEquals(BookingStatus.CONFIRMED, b.getStatus());
    }

    @Test
    void rejectsOverlappingBooking() {
        service.book(req(alice, "10:00", "11:00", 4));
        RoomUnavailableException e = assertThrows(RoomUnavailableException.class,
                () -> service.book(req(bob, "10:30", "11:30", 2)));
        assertNotNull(e.getMessage());
    }

    @Test
    void allowsBackToBackBookings() {
        service.book(req(alice, "10:00", "11:00", 4));
        assertNotNull(service.book(req(bob, "11:00", "12:00", 2)));
        assertNotNull(service.book(req(bob, "09:00", "10:00", 2)));
    }

    @Test
    void sameSlotInDifferentRoomsIsAllowed() {
        String other = admin.addRoom(floor.getFloorId(), 4, Set.of()).getRoomId();
        service.book(req(alice, "10:00", "11:00", 4));
        assertNotNull(service.book(req(other, bob, "10:00", "11:00", 2)));
    }

    // ----- validation (A6) -----

    @Test void rejectsStartEqualToEnd()   { assertThrows(ValidationException.class, () -> service.book(req(alice, "10:00", "10:00", 2))); }
    @Test void rejectsStartAfterEnd()     { assertThrows(ValidationException.class, () -> service.book(req(alice, "11:00", "10:00", 2))); }
    @Test void rejectsStartInThePast()    { assertThrows(ValidationException.class, () -> service.book(req(alice, "07:00", "09:00", 2))); }
    @Test void rejectsZeroAttendees()     { assertThrows(ValidationException.class, () -> service.book(req(alice, "10:00", "11:00", 0))); }
    @Test void rejectsNegativeAttendees() { assertThrows(ValidationException.class, () -> service.book(req(alice, "10:00", "11:00", -1))); }
    @Test void rejectsOverCapacity()      { assertThrows(ValidationException.class, () -> service.book(req(alice, "10:00", "11:00", 7))); }
    @Test void acceptsExactCapacity()     { assertNotNull(service.book(req(alice, "10:00", "11:00", 6))); }
    @Test void acceptsStartExactlyNow()   { assertNotNull(service.book(req(alice, "08:00", "09:00", 2))); }

    @Test
    void rejectsMissingFields() {
        assertThrows(ValidationException.class, () -> service.book(null));
        assertThrows(ValidationException.class,
                () -> service.book(new BookingRequest(null, alice, 2, t("10:00"), t("11:00"))));
        assertThrows(ValidationException.class,
                () -> service.book(new BookingRequest(roomId, null, 2, t("10:00"), t("11:00"))));
        assertThrows(ValidationException.class,
                () -> service.book(new BookingRequest(roomId, alice, 2, null, t("11:00"))));
    }

    // ----- references (I3) -----

    @Test void rejectsUnknownRoom()      { assertThrows(NotFoundException.class, () -> service.book(req("R-404", alice, "10:00", "11:00", 2))); }
    @Test void rejectsUnknownOrganizer() { assertThrows(NotFoundException.class, () -> service.book(req("E-404", "10:00", "11:00", 2))); }

    // ----- operational cascade (I6) -----

    @Test
    void nonOperationalRoomCannotBeBooked() {
        admin.setRoomOperational(roomId, false);
        assertThrows(RoomUnavailableException.class, () -> service.book(req(alice, "10:00", "11:00", 2)));
    }

    @Test
    void nonOperationalFloorBlocksItsRooms() {
        admin.setFloorOperational(floor.getFloorId(), false);
        assertThrows(RoomUnavailableException.class, () -> service.book(req(alice, "10:00", "11:00", 2)));
    }

    @Test
    void nonOperationalBuildingBlocksItsRooms() {
        admin.setBuildingOperational(building.getBuildingId(), false);
        assertThrows(RoomUnavailableException.class, () -> service.book(req(alice, "10:00", "11:00", 2)));
    }

    @Test
    void reEnablingRestoresBookability() {
        admin.setBuildingOperational(building.getBuildingId(), false);
        admin.setBuildingOperational(building.getBuildingId(), true);
        assertNotNull(service.book(req(alice, "10:00", "11:00", 2)));
    }

    @Test
    void failedBookingStoresNothing() {
        assertThrows(ValidationException.class, () -> service.book(req(alice, "10:00", "11:00", 7)));
        assertEquals(0, admin.getBookingsForRoom(roomId, t("00:00")).size());
        assertEquals(0, admin.getBookingsForEmployee(alice, t("00:00")).size());
    }
}
```

**`CancelTest.java`**

```java
package com.meetingrooms;

import com.meetingrooms.exception.NotFoundException;
import com.meetingrooms.exception.UnauthorizedException;
import com.meetingrooms.exception.ValidationException;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.BookingStatus;
import com.meetingrooms.support.BookingTestFixture;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BookingService.cancel(): organizer only (A2, I5), before start (A7), exactly once (I4). */
class CancelTest extends BookingTestFixture {

    @Test
    void organizerCancelsAndSlotIsFreed() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        service.cancel(b.getBookingId(), alice);

        assertEquals(BookingStatus.CANCELLED, b.getStatus());
        assertNotNull(service.book(req(bob, "10:00", "11:00", 2)));    // rebookable
    }

    @Test
    void nonOrganizerCannotCancel() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        assertThrows(UnauthorizedException.class, () -> service.cancel(b.getBookingId(), bob));
        assertEquals(BookingStatus.CONFIRMED, b.getStatus());
    }

    @Test
    void nullRequesterCannotCancel() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        assertThrows(UnauthorizedException.class, () -> service.cancel(b.getBookingId(), null));
    }

    @Test
    void unknownBookingIsNotFound() {
        assertThrows(NotFoundException.class, () -> service.cancel("no-such-booking", alice));
    }

    @Test
    void secondCancelIsRejected() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        service.cancel(b.getBookingId(), alice);
        assertThrows(ValidationException.class, () -> service.cancel(b.getBookingId(), alice));
    }

    @Test
    void cannotCancelMeetingInProgress() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        clock.setInstant(t("10:30"));
        assertThrows(ValidationException.class, () -> service.cancel(b.getBookingId(), alice));
        assertEquals(BookingStatus.CONFIRMED, b.getStatus());
    }

    @Test
    void cannotCancelAtExactStartTime() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        clock.setInstant(t("10:00"));
        assertThrows(ValidationException.class, () -> service.cancel(b.getBookingId(), alice));
    }

    @Test
    void canCancelOneMinuteBeforeStart() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        clock.setInstant(t("09:59"));
        service.cancel(b.getBookingId(), alice);
        assertEquals(BookingStatus.CANCELLED, b.getStatus());
    }

    /** Service-level regression: a stale cancel after rebooking must not reopen the slot. */
    @Test
    void staleCancelDoesNotReopenRebookedSlot() {
        Booking first = service.book(req(alice, "10:00", "11:00", 2));
        service.cancel(first.getBookingId(), alice);
        Booking second = service.book(req(bob, "10:00", "11:00", 2));

        assertThrows(ValidationException.class, () -> service.cancel(first.getBookingId(), alice));
        assertEquals(BookingStatus.CONFIRMED, second.getStatus());
        assertTrue(admin.getBookingsForRoom(roomId, t("00:00")).contains(second));
        assertThrows(com.meetingrooms.exception.RoomUnavailableException.class,
                () -> service.book(req(alice, "10:00", "11:00", 2)));
    }
}
```

**`SearchTest.java`**

```java
package com.meetingrooms;

import com.meetingrooms.dto.SearchCriteria;
import com.meetingrooms.exception.NotFoundException;
import com.meetingrooms.exception.ValidationException;
import com.meetingrooms.model.Amenity;
import com.meetingrooms.model.Building;
import com.meetingrooms.model.Room;
import com.meetingrooms.support.BookingTestFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * BookingService.search(). Rooms (after setup):
 * <pre>
 *   small : capacity 3,  no amenities,            building 1
 *   room  : capacity 6,  PROJECTOR,                building 1   (fixture default)
 *   remote: capacity 8,  no amenities,            building 2
 *   big   : capacity 12, PROJECTOR + VIDEO_CONF,   building 1
 * </pre>
 */
class SearchTest extends BookingTestFixture {

    private String small;
    private String big;
    private String remote;
    private Building other;

    @BeforeEach
    void addRooms() {
        small = admin.addRoom(floor.getFloorId(), 3, Set.of()).getRoomId();
        big = admin.addRoom(floor.getFloorId(), 12, Set.of(Amenity.PROJECTOR, Amenity.VIDEO_CONF)).getRoomId();
        other = admin.addBuilding("2 Side Street");
        remote = admin.addRoom(admin.addFloor(other.getBuildingId(), 1).getFloorId(), 8, Set.of()).getRoomId();
    }

    private List<String> search(int attendees, String buildingId, Amenity... amenities) {
        return service.search(new SearchCriteria(t("10:00"), t("11:00"), attendees, buildingId, Set.of(amenities)))
                      .stream().map(Room::getRoomId).toList();
    }

    @Test
    void returnsAllFreeRoomsSmallestFirst() {
        assertEquals(List.of(small, roomId, remote, big), search(2, null));
    }

    @Test
    void filtersByCapacity() {
        assertEquals(List.of(remote, big), search(7, null));
        assertEquals(List.of(), search(13, null));
    }

    @Test
    void filtersByAllRequestedAmenities() {
        assertEquals(List.of(roomId, big), search(2, null, Amenity.PROJECTOR));
        assertEquals(List.of(big), search(2, null, Amenity.PROJECTOR, Amenity.VIDEO_CONF));
        assertEquals(List.of(), search(2, null, Amenity.TV));
    }

    @Test
    void filtersByBuilding() {
        assertEquals(List.of(remote), search(2, other.getBuildingId()));
        assertEquals(List.of(small, roomId, big), search(2, building.getBuildingId()));
    }

    @Test
    void excludesOverlappingButKeepsBackToBack() {
        service.book(req(small, alice, "09:00", "10:00", 2));    // back-to-back: still free 10-11
        service.book(req(roomId, alice, "10:30", "11:30", 2));   // overlaps: excluded
        assertEquals(List.of(small, remote, big), search(2, null));
    }

    @Test
    void cancelledBookingDoesNotBlockSearch() {
        var b = service.book(req(roomId, alice, "10:00", "11:00", 2));
        service.cancel(b.getBookingId(), alice);
        assertEquals(List.of(small, roomId, remote, big), search(2, null));
    }

    @Test
    void excludesNonOperationalAtEveryLevel() {
        admin.setRoomOperational(small, false);
        admin.setBuildingOperational(other.getBuildingId(), false);
        assertEquals(List.of(roomId, big), search(2, null));

        admin.setFloorOperational(floor.getFloorId(), false);
        assertEquals(List.of(), search(2, null));
    }

    @Test
    void unknownBuildingIsNotFound() {
        assertThrows(NotFoundException.class, () -> search(2, "B-404"));
    }

    @Test
    void invalidWindowIsRejected() {
        assertThrows(ValidationException.class,
                () -> service.search(new SearchCriteria(t("07:00"), t("09:00"), 2, null, null)));
        assertThrows(ValidationException.class,
                () -> service.search(new SearchCriteria(t("11:00"), t("10:00"), 2, null, null)));
        assertThrows(ValidationException.class,
                () -> service.search(new SearchCriteria(t("10:00"), t("11:00"), 0, null, null)));
        assertThrows(ValidationException.class, () -> service.search(null));
    }
}
```

**`AdminServiceTest.java`**

```java
package com.meetingrooms;

import com.meetingrooms.exception.NotFoundException;
import com.meetingrooms.exception.ValidationException;
import com.meetingrooms.model.Amenity;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.Building;
import com.meetingrooms.model.Floor;
import com.meetingrooms.model.Role;
import com.meetingrooms.model.Room;
import com.meetingrooms.support.BookingTestFixture;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** AdminService: set-up validation, uniqueness (I8), and read-only views (A3). */
class AdminServiceTest extends BookingTestFixture {

    // ----- set-up -----

    @Test
    void buildsHierarchy() {
        Building b = admin.addBuilding("9 Park Lane");
        Floor f = admin.addFloor(b.getBuildingId(), 3);
        Room r = admin.addRoom(f.getFloorId(), 10, Set.of(Amenity.TV));

        assertEquals(List.of(f), b.getFloors());
        assertEquals(List.of(r), f.getRooms());
        assertEquals(b.getBuildingId(), f.getBuildingId());
        assertEquals(Set.of(Amenity.TV), r.getAmenities());
        assertTrue(r.isOperational());
    }

    @Test
    void generatedIdsAreUnique() {
        String a = admin.addEmployee("Carol", Role.ADMIN).getEmployeeId();
        String b = admin.addEmployee("Dave", Role.EMPLOYEE).getEmployeeId();
        assertTrue(!a.equals(b));
    }

    @Test void rejectsBlankAddress()   { assertThrows(ValidationException.class, () -> admin.addBuilding("  ")); }
    @Test void rejectsZeroCapacity()   { assertThrows(ValidationException.class, () -> admin.addRoom(floor.getFloorId(), 0, Set.of())); }
    @Test void rejectsBlankName()      { assertThrows(ValidationException.class, () -> admin.addEmployee("", Role.EMPLOYEE)); }
    @Test void rejectsNullRole()       { assertThrows(ValidationException.class, () -> admin.addEmployee("Eve", null)); }
    @Test void nullAmenitiesMeansNone() { assertEquals(Set.of(), admin.addRoom(floor.getFloorId(), 2, null).getAmenities()); }

    @Test
    void floorNumberIsUniquePerBuilding() {
        assertThrows(ValidationException.class, () -> admin.addFloor(building.getBuildingId(), 1));
        Building other = admin.addBuilding("2 Side Street");
        assertNotNull(admin.addFloor(other.getBuildingId(), 1));     // same number, other building: fine
    }

    @Test
    void unknownParentsAreNotFound() {
        assertThrows(NotFoundException.class, () -> admin.addFloor("B-404", 1));
        assertThrows(NotFoundException.class, () -> admin.addRoom("F-404", 4, Set.of()));
        assertThrows(NotFoundException.class, () -> admin.setBuildingOperational("B-404", false));
        assertThrows(NotFoundException.class, () -> admin.setFloorOperational("F-404", false));
        assertThrows(NotFoundException.class, () -> admin.setRoomOperational("R-404", false));
    }

    // ----- views -----

    @Test
    void viewsExcludeCancelledAndEndedBookings() {
        Booking keep = service.book(req(alice, "10:00", "11:00", 2));
        Booking cancelled = service.book(req(alice, "12:00", "13:00", 2));
        service.cancel(cancelled.getBookingId(), alice);

        assertEquals(List.of(keep), admin.getBookingsForRoom(roomId, t("08:00")));
        assertEquals(List.of(keep), admin.getBookingsForEmployee(alice, t("08:00")));
        assertEquals(List.of(), admin.getBookingsForRoom(roomId, t("11:00")));   // ended exactly at 11:00
    }

    @Test
    void bookingInProgressIsIncludedFromMidMeeting() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        assertEquals(List.of(b), admin.getBookingsForRoom(roomId, t("10:30")));
    }

    @Test
    void employeeViewSpansRoomsAndIsOrderedByStart() {
        String other = admin.addRoom(floor.getFloorId(), 4, Set.of()).getRoomId();
        Booking late = service.book(req(roomId, alice, "15:00", "16:00", 2));
        Booking early = service.book(req(other, alice, "09:00", "10:00", 2));
        service.book(req(bob, "11:00", "12:00", 2));                             // Bob's, not Alice's

        assertEquals(List.of(early, late), admin.getBookingsForEmployee(alice, t("08:00")));
    }

    @Test
    void roomViewIsOrderedByStart() {
        Booking second = service.book(req(alice, "14:00", "15:00", 2));
        Booking first = service.book(req(bob, "09:00", "10:00", 2));
        assertEquals(List.of(first, second), admin.getBookingsForRoom(roomId, t("08:00")));
    }

    @Test
    void viewsOfUnknownTargetsAreNotFound() {
        assertThrows(NotFoundException.class, () -> admin.getBookingsForRoom("R-404", t("08:00")));
        assertThrows(NotFoundException.class, () -> admin.getBookingsForEmployee("E-404", t("08:00")));
        assertThrows(ValidationException.class, () -> admin.getBookingsForRoom(roomId, null));
    }

    @Test
    void employeeWithNoBookingsHasEmptyView() {
        assertEquals(List.of(), admin.getBookingsForEmployee(bob, t("08:00")));
    }
}
```

**`ConcurrencyTest.java`**

```java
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
```

---

## 11. Verification

**Result:** 150 test executions (counting parameterized rows and repetitions), 0 failures.

To confirm the tests detect real defects, known bugs were injected one at a time and the suite was re-run:

| Injected bug                                              | Detected | Failing tests (examples)                                                      |
| --------------------------------------------------------- | -------- | ----------------------------------------------------------------------------- |
| Back-to-back treated as a conflict (`<=` instead of `<`)  | Yes      | `allIntervalRelations [back-to-back ...]`, `allowsBackToBackBookings`         |
| Lock removed from `addIfNoConflict` (check-then-act race) | Yes      | `overlappingRequestsNeverProduceOverlaps` (20/20), identical requests (11/20) |
| Ceiling neighbour not checked                             | Yes      | `allIntervalRelations [contains, overlaps start, ...]`, neighbour test        |
| Cancel status guard removed                               | Yes      | `secondCancelIsRejected`, stale-cancel tests, concurrent cancel (20/20)       |

The race bug was caught in only 11 of 20 runs of the identical-request test, which is why concurrency tests are repeated.

---

## 12. Known Limitations and Extension Points

| Topic                      | Current behaviour              | Extension                                                                              |
| -------------------------- | ------------------------------ | -------------------------------------------------------------------------------------- |
| Admin authorization        | Not enforced; `Role` is stored | Add `actorId` to admin methods and check `Role.ADMIN`                                  |
| Bookings in disabled rooms | Kept (A8)                      | Cancel or flag them and notify organizers                                              |
| Validation rules           | Fixed in `validateWindow`      | `List<BookingRule>` (strategy) for limits and business hours                           |
| Buffer between meetings    | None                           | Change only `Booking.overlaps` to compare against `end + buffer`                       |
| Recurring or multi-room    | Not supported                  | Take several room locks in a fixed order (by room ID)                                  |
| Notifications              | None                           | Event listener called after a successful write                                         |
| Persistence                | In memory                      | New repository implementations; DB enforces I1 (e.g. exclusion constraint or row lock) |
| Search at large scale      | Scans all rooms                | Index rooms by building and capacity                                                   |

---
