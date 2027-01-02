package com.bookfriend.gateway.config;

import jakarta.validation.constraints.Min;
import java.util.ArrayList;
import java.util.List;

public class Renewal {
    @Min(1)
    private int graceHours = 72;

    @Min(1)
    private int reminderDays = 3;

    private List<Integer> retryOffsetsHours = new ArrayList<>(List.of(6, 24));

    public int getGraceHours() {
        return graceHours;
    }

    public void setGraceHours(int graceHours) {
        this.graceHours = graceHours;
    }

    public int getReminderDays() {
        return reminderDays;
    }

    public void setReminderDays(int reminderDays) {
        this.reminderDays = reminderDays;
    }

    public List<Integer> getRetryOffsetsHours() {
        return retryOffsetsHours;
    }

    public void setRetryOffsetsHours(List<Integer> retryOffsetsHours) {
        this.retryOffsetsHours = retryOffsetsHours == null ? new ArrayList<>() : retryOffsetsHours;
    }
}
