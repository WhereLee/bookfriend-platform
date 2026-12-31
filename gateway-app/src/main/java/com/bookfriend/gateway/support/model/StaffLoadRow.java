package com.bookfriend.gateway.support.model;

/** Open/in-progress ticket count for one staff user (dispatch load). */
public class StaffLoadRow {

    private Long opsId;
    private Integer openCount;

    public Long getOpsId() {
        return opsId;
    }

    public void setOpsId(Long opsId) {
        this.opsId = opsId;
    }

    public Integer getOpenCount() {
        return openCount;
    }

    public void setOpenCount(Integer openCount) {
        this.openCount = openCount;
    }
}
