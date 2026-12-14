package com.bookfriend.foundation.core.internal;

import com.bookfriend.foundation.catalog.persistence.SessionOwner;
import com.bookfriend.foundation.catalog.service.SessionOwnerService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/session-owners")
public class InternalSessionOwnerController {

    private final SessionOwnerService owners;

    public InternalSessionOwnerController(SessionOwnerService owners) {
        this.owners = owners;
    }

    @PostMapping
    public Ack register(@RequestBody RegisterRequest body) {
        owners.register(body.user_id(), body.session_id(), body.book_id());
        return new Ack(true);
    }

    @DeleteMapping("/{sessionId}")
    public Ack remove(@PathVariable String sessionId, @RequestParam("user_id") long userId) {
        owners.remove(userId, sessionId);
        return new Ack(true);
    }

    @GetMapping("/{sessionId}")
    public OwnerView owner(@PathVariable String sessionId) {
        SessionOwner owner = owners.ownerOf(sessionId);
        if (owner == null) {
            return new OwnerView(false, null, null);
        }
        return new OwnerView(true, owner.userId(), owner.bookId());
    }

    public record RegisterRequest(String session_id, long book_id, long user_id) {
    }

    public record Ack(boolean ok) {
    }

    public record OwnerView(boolean owned, Long user_id, Long book_id) {
    }
}
