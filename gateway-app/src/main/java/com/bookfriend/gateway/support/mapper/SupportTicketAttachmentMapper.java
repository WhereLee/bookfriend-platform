package com.bookfriend.gateway.support.mapper;

import com.bookfriend.gateway.support.model.SupportTicketAttachmentRow;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** Attachment rows for support tickets (content is loaded only by {@code selectContent}). */
@Mapper
public interface SupportTicketAttachmentMapper {

    int insert(SupportTicketAttachmentRow row);

    List<SupportTicketAttachmentRow> listByTicket(@Param("ticketId") long ticketId);

    SupportTicketAttachmentRow selectContent(@Param("ticketId") long ticketId, @Param("id") long id);

    int countByTicket(@Param("ticketId") long ticketId);

    /** SUP-18: rolling upload count / bytes per uploader (quota enforcement). */
    int countByUploaderSince(@Param("uploaderId") long uploaderId, @Param("since") java.time.Instant since);

    long sumBytesByUploaderSince(@Param("uploaderId") long uploaderId, @Param("since") java.time.Instant since);

    /** SUP-16: storage keys still referenced by rows (used by the orphan file cleaner). */
    List<String> listStorageKeys();

    SupportTicketAttachmentRow selectMeta(@Param("ticketId") long ticketId, @Param("id") long id);
}
