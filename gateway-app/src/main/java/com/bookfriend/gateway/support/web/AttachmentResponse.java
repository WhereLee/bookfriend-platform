package com.bookfriend.gateway.support.web;

import com.bookfriend.gateway.support.service.SupportTicketAttachmentService;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** Builds the attachment download response shared by the reader and ops ticket controllers. */
public final class AttachmentResponse {

    private AttachmentResponse() {}

    public static ResponseEntity<ByteArrayResource> of(SupportTicketAttachmentService.AttachmentContent content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(content.contentType()));
        headers.setContentLength(content.sizeBytes());
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(content.fileName(), StandardCharsets.UTF_8)
                .build());
        headers.set("X-Content-Type-Options", "nosniff");
        headers.setCacheControl(CacheControl.noStore());
        return ResponseEntity.ok().headers(headers).body(new ByteArrayResource(content.content()));
    }
}
