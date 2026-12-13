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
