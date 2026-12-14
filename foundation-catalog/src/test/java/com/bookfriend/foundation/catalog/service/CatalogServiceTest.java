package com.bookfriend.foundation.catalog.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.catalog.domain.Book;
import com.bookfriend.foundation.catalog.domain.BookStatus;
import com.bookfriend.foundation.catalog.domain.Upload;
import com.bookfriend.foundation.catalog.domain.UploadStatus;
import com.bookfriend.foundation.catalog.persistence.BookMapper;
import com.bookfriend.foundation.catalog.persistence.UploadMapper;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class CatalogServiceTest {

    private static final long USER_ID = 7L;
    private static final String SHA = "a".repeat(64);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    private UploadMapper uploads;
    private BookMapper books;
    private FileStorage storage;
    private CatalogService service;

    @BeforeEach
    void setUp() {
        uploads = mock(UploadMapper.class);
        books = mock(BookMapper.class);
        storage = mock(FileStorage.class);
        service = new CatalogService(uploads, books, storage, CLOCK);
        when(storage.store(eq(USER_ID), any()))
                .thenReturn(new FileStorage.Stored("7/new.bin", SHA, 3L));
    }

    @AfterEach
    void clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void insertWritesFingerprintFromUploadSha256() {
        when(uploads.findByOwnerAndSha(USER_ID, SHA)).thenReturn(null);
        when(uploads.lastInsertId()).thenReturn(11L);
        when(books.lastInsertId()).thenReturn(22L);
        Book created = new Book(22L, USER_ID, "douluo", "upload", 11L,
                BookStatus.REGISTERED, null, SHA, LocalDateTime.now(CLOCK));
        when(books.findById(22L)).thenReturn(created);

        Book result = service.upload(USER_ID, "douluo.txt", new ByteArrayInputStream("abc".getBytes()));

        assertSame(created, result);
        verify(uploads).insert(eq(USER_ID), eq("douluo.txt"), eq(SHA), eq(3L), eq("7/new.bin"),
                eq(UploadStatus.STORED.name()), any());
        verify(books).insert(eq(USER_ID), eq("douluo"), eq("upload"), eq(11L),
                eq(BookStatus.REGISTERED.name()), eq(SHA), any());
        verify(storage, never()).deleteQuietly(any());
    }

    @Test
    void deduplicatedUploadReturnsExistingBookWithoutInserting() {
        Upload existing = new Upload(11L, USER_ID, "douluo.txt", SHA, 3L, "7/old.bin",
                UploadStatus.STORED, LocalDateTime.now(CLOCK));
        Book existingBook = new Book(22L, USER_ID, "douluo", "upload", 11L,
                BookStatus.REGISTERED, null, SHA, LocalDateTime.now(CLOCK));
        when(uploads.findByOwnerAndSha(USER_ID, SHA)).thenReturn(existing);
        when(books.findByUploadId(11L)).thenReturn(existingBook);

        Book result = service.upload(USER_ID, "douluo.txt", new ByteArrayInputStream("abc".getBytes()));

        assertSame(existingBook, result);
        verify(storage).deleteQuietly("7/new.bin");
        verify(books, never()).insert(anyLong(), any(), any(), anyLong(), any(), any(), any());
    }

    @Test
    void duplicateBookInsertReturnsExistingWinnerInsteadOfCreatingSecondBook() {
        when(uploads.findByOwnerAndSha(USER_ID, SHA)).thenReturn(null);
        when(uploads.lastInsertId()).thenReturn(11L);
        doThrow(new DuplicateKeyException("uk_cat_books_upload"))
                .when(books).insert(anyLong(), any(), any(), anyLong(), any(), any(), any());
        Book winner = new Book(22L, USER_ID, "douluo", "upload", 11L,
                BookStatus.REGISTERED, null, SHA, LocalDateTime.now(CLOCK));
        when(books.lockByUploadId(11L)).thenReturn(winner);

        Book result = service.upload(USER_ID, "douluo.txt", new ByteArrayInputStream("abc".getBytes()));

        assertSame(winner, result);
        verify(books).lockByUploadId(11L);
    }

    @Test
    void dbFailureAfterStoreDeletesOrphanFile() {
        when(uploads.findByOwnerAndSha(USER_ID, SHA)).thenReturn(null);
        doThrow(new IllegalStateException("db down")).when(uploads)
                .insert(anyLong(), any(), any(), anyLong(), any(), any(), any());

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> service.upload(USER_ID, "douluo.txt", new ByteArrayInputStream("abc".getBytes())));

        assertEquals("db down", error.getMessage());
        verify(storage).deleteQuietly("7/new.bin");
        verify(books, never()).insert(anyLong(), any(), any(), anyLong(), any(), any(), any());
    }

    @Test
    void rollbackAfterCommitPointDeletesStoredFileViaSynchronization() {
        TransactionSynchronizationManager.initSynchronization();
        when(uploads.findByOwnerAndSha(USER_ID, SHA)).thenReturn(null);
        when(uploads.lastInsertId()).thenReturn(11L);
        when(books.lastInsertId()).thenReturn(22L);
        when(books.findById(22L)).thenReturn(new Book(22L, USER_ID, "douluo", "upload", 11L,
                BookStatus.REGISTERED, null, SHA, LocalDateTime.now(CLOCK)));

        service.upload(USER_ID, "douluo.txt", new ByteArrayInputStream("abc".getBytes()));
        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        }

        verify(storage).deleteQuietly("7/new.bin");
    }
}
