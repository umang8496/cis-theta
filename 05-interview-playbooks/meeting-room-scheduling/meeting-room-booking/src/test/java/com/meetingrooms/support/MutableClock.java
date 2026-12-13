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
