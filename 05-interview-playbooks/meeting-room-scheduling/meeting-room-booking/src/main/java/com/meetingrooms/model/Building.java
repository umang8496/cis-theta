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
