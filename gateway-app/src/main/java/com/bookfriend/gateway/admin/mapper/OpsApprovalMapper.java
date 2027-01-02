package com.bookfriend.gateway.admin.mapper;

import com.bookfriend.gateway.admin.model.OpsApprovalRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code ops_approvals} (four-eyes approvals). */
@Mapper
public interface OpsApprovalMapper {

    int insert(OpsApprovalRow row);

    OpsApprovalRow selectById(@Param("id") long id);

    OpsApprovalRow selectByIdForUpdate(@Param("id") long id);

    int markApproved(@Param("id") long id, @Param("approverId") long approverId, @Param("now") Instant now);

    int markRejected(@Param("id") long id, @Param("approverId") long approverId, @Param("now") Instant now);

    List<OpsApprovalRow> list(
            @Param("status") String status, @Param("beforeId") Long beforeId, @Param("limit") int limit);
}
