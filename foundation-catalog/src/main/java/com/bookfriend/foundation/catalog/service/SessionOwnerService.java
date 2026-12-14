package com.bookfriend.foundation.catalog.service;

import com.bookfriend.foundation.catalog.persistence.SessionOwner;
import com.bookfriend.foundation.catalog.persistence.SessionOwnerMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SessionOwnerService {

    private final SessionOwnerMapper owners;
    private final CatalogService catalog;
    private final Clock clock;

    public SessionOwnerService(SessionOwnerMapper owners, CatalogService catalog, Clock clock) {
        this.owners = owners;
        this.catalog = catalog;
        this.clock = clock;
    }

    @Transactional
    public void register(long userId, String sessionId, long bookId) {
        catalog.getOwnedBook(userId, bookId);
        if (owners.findBySession(sessionId) != null) {
            throw new CatalogExceptions.SessionOwnerConflictException();
        }
        try {
            owners.insert(sessionId, bookId, userId, LocalDateTime.now(clock));
        } catch (DuplicateKeyException race) {
            throw new CatalogExceptions.SessionOwnerConflictException();
        }
    }

    public void remove(long userId, String sessionId) {
        owners.deleteOwned(sessionId, userId);
    }

    public boolean isOwnedBy(long userId, String sessionId) {
        SessionOwner owner = owners.findBySession(sessionId);
        return owner != null && owner.userId() == userId;
    }

    public SessionOwner ownerOf(String sessionId) {
        return owners.findBySession(sessionId);
    }
}
