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
