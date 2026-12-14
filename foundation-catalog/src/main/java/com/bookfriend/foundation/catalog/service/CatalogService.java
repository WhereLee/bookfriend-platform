package com.bookfriend.foundation.catalog.service;

import com.bookfriend.foundation.catalog.domain.Book;
import com.bookfriend.foundation.catalog.domain.BookStatus;
import com.bookfriend.foundation.catalog.domain.Upload;
import com.bookfriend.foundation.catalog.domain.UploadStatus;
import com.bookfriend.foundation.catalog.persistence.BookMapper;
import com.bookfriend.foundation.catalog.persistence.UploadMapper;
import java.io.InputStream;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class CatalogService {

    private final UploadMapper uploads;
    private final BookMapper books;
    private final FileStorage storage;
    private final Clock clock;

    public CatalogService(UploadMapper uploads, BookMapper books, FileStorage storage, Clock clock) {
        this.uploads = uploads;
        this.books = books;
        this.storage = storage;
        this.clock = clock;
    }

    @Transactional
    public Book upload(long userId, String originalName, InputStream data) {
        FileStorage.Stored stored = storage.store(userId, data);
        registerRollbackCleanup(stored.storageKey());
        try {
            return persistUpload(userId, originalName, stored);
        } catch (RuntimeException error) {

            storage.deleteQuietly(stored.storageKey());
            throw error;
        }
    }

    private Book persistUpload(long userId, String originalName, FileStorage.Stored stored) {
        Upload existing = uploads.findByOwnerAndSha(userId, stored.sha256());
        if (existing != null) {
            storage.deleteQuietly(stored.storageKey());
            Book deduplicated = books.findByUploadId(existing.id());
            if (deduplicated != null) {
                return deduplicated;
            }
        }

        long uploadId;
        if (existing != null) {
            uploadId = existing.id();
        } else {
            LocalDateTime now = LocalDateTime.now(clock);
            try {
                uploads.insert(userId, safeName(originalName), stored.sha256(), stored.size(),
                        stored.storageKey(), UploadStatus.STORED.name(), now);
                uploadId = uploads.lastInsertId();
            } catch (DuplicateKeyException race) {
                storage.deleteQuietly(stored.storageKey());
                Upload winner = uploads.lockByOwnerAndSha(userId, stored.sha256());
                if (winner == null) {
                    throw race;
                }
                Book deduplicated = books.lockByUploadId(winner.id());
                if (deduplicated != null) {
                    return deduplicated;
                }
                uploadId = winner.id();
            }
        }


        try {
            books.insert(userId, titleOf(originalName), "upload", uploadId,
                    BookStatus.REGISTERED.name(), stored.sha256(), LocalDateTime.now(clock));
        } catch (DuplicateKeyException raced) {
            Book winner = books.lockByUploadId(uploadId);
            if (winner != null) {
                return winner;
            }
            throw raced;
        }
        return books.findById(books.lastInsertId());
    }

    private void registerRollbackCleanup(String storageKey) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) {
                    storage.deleteQuietly(storageKey);
                }
            }
        });
    }

    public List<Book> listBooks(long userId) {
        return books.listByOwner(userId);
    }

    public Book getOwnedBook(long userId, long bookId) {
        Book book = books.findById(bookId);
        if (book == null || book.ownerUserId() != userId) {
            throw new CatalogExceptions.BookNotFoundException();
        }
        return book;
    }

    public Book bookOwnerOf(long bookId) {
        Book book = books.findById(bookId);
        if (book == null) {
            throw new CatalogExceptions.BookNotFoundException();
        }
        return book;
    }

    private static String safeName(String originalName) {
        String name = originalName == null || originalName.isBlank() ? "upload" : originalName.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        return name.length() > 255 ? name.substring(0, 255) : name;
    }

    private static String titleOf(String originalName) {
        String name = safeName(originalName);
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        name = name.trim();
        if (name.isEmpty()) {
            name = "未命名";
        }
        return name.length() > 200 ? name.substring(0, 200) : name;
    }
}
