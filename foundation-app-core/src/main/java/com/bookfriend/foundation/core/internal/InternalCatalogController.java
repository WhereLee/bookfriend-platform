package com.bookfriend.foundation.core.internal;

import com.bookfriend.foundation.catalog.domain.Book;
import com.bookfriend.foundation.catalog.service.CatalogExceptions;
import com.bookfriend.foundation.catalog.service.CatalogService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/books")
public class InternalCatalogController {

    private final CatalogService catalog;

    public InternalCatalogController(CatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/{bookId}")
    public BookView owner(@PathVariable long bookId) {
        try {
            Book book = catalog.bookOwnerOf(bookId);
            return new BookView(true, book.id(), book.ownerUserId());
        } catch (CatalogExceptions.BookNotFoundException notFound) {
            return new BookView(false, bookId, null);
        }
    }

    public record BookView(boolean exists, long book_id, Long owner_user_id) {
    }
}
