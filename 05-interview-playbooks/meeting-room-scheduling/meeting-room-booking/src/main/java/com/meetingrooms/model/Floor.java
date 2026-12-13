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
