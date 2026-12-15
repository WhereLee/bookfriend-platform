package com.bookfriend.foundation.core.internal;

import com.bookfriend.foundation.catalog.domain.Book;
import com.bookfriend.foundation.catalog.service.CatalogExceptions;
import com.bookfriend.foundation.catalog.service.CatalogService;
import com.bookfriend.foundation.core.catalog.CatalogCache;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/books")
public class InternalCatalogController {

    private final CatalogService catalog;
    private final CatalogCache cache;

    public InternalCatalogController(CatalogService catalog, CatalogCache cache) {
        this.catalog = catalog;
        this.cache = cache;
    }

    @GetMapping("/{bookId}")
    public BookView owner(@PathVariable long bookId) {
        try {
            Book book = cache.book(bookId, () -> catalog.bookOwnerOf(bookId));
            return new BookView(true, book.id(), book.ownerUserId());
        } catch (CatalogExceptions.BookNotFoundException notFound) {
            return new BookView(false, bookId, null);
        }
    }

    public record BookView(boolean exists, long book_id, Long owner_user_id) {
    }
}
