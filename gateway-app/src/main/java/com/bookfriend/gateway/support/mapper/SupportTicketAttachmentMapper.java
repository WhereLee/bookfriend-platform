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

    SupportTicketAttachmentRow selectMeta(@Param("ticketId") long ticketId, @Param("id") long id);
}
