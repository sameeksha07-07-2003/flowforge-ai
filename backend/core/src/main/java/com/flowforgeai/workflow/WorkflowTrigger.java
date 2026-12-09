package com.flowforgeai.workflow;

import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;

import com.flowforgeai.workflow.WorkflowDefinition.Issue;
import jakarta.validation.constraints.Size;

record WorkflowTrigger(Mode mode, Frequency frequency, @Size(max = 5) String time,
                       @Size(max = 80) String timeZone, DayOfWeek weekday) {
    static final WorkflowTrigger MANUAL = new WorkflowTrigger(Mode.MANUAL, null, null, null, null);

    enum Mode { MANUAL, SCHEDULED }
    enum Frequency { DAILY, WEEKLY }

    WorkflowTrigger {
        if (mode == null) mode = Mode.MANUAL;
    }

    List<Issue> issues() {
        if (mode == Mode.MANUAL) return List.of();
        var issues = new ArrayList<Issue>();
        if (frequency == null) issues.add(new Issue(null, "trigger.frequency", "Choose how often to repeat."));
        if (frequency == Frequency.WEEKLY && weekday == null) {
            issues.add(new Issue(null, "trigger.weekday", "Choose a day of the week."));
        }
        if (time == null || !time.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) {
            issues.add(new Issue(null, "trigger.time", "Enter a schedule time."));
        }
        if (timeZone == null || !ZoneId.getAvailableZoneIds().contains(timeZone)) {
            issues.add(new Issue(null, "trigger.timeZone", "Choose a valid time zone."));
        }
        return issues;
    }

    Instant nextAfter(Instant after) {
        if (mode == Mode.MANUAL) return null;
        ZoneId zone = ZoneId.of(timeZone);
        LocalTime localTime = LocalTime.parse(time);
        var date = after.atZone(zone).toLocalDate();
        if (frequency == Frequency.WEEKLY) date = date.with(TemporalAdjusters.nextOrSame(weekday));
        var occurrence = date.atTime(localTime).atZone(zone).toInstant();
        if (occurrence.isAfter(after)) return occurrence;
        return date.plusDays(frequency == Frequency.WEEKLY ? 7 : 1).atTime(localTime).atZone(zone).toInstant();
    }
}
