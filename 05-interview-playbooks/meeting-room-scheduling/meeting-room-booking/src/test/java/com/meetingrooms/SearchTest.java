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
