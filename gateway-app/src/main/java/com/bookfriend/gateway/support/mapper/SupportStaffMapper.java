package com.bookfriend.gateway.support.mapper;

import com.bookfriend.gateway.support.model.StaffLoadRow;
import com.bookfriend.gateway.support.model.SupportStaffRow;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** Staff (human operator) rota/capacity rows used by dispatch and claim. */
@Mapper
public interface SupportStaffMapper {

    int upsert(SupportStaffRow row);

    SupportStaffRow selectById(@Param("id") long id);

    SupportStaffRow selectByUserId(@Param("userId") long userId);

    /** Row-locks the staff profile so concurrent claims/dispatches serialize on the capacity check. */
    SupportStaffRow selectByUserIdForUpdate(@Param("userId") long userId);

    List<SupportStaffRow> listAll();

    /** Open/in-progress ticket counts grouped by assignee user id ({@code opsId} / {@code openCount}). */
    List<StaffLoadRow> selectOpenLoads();
}
