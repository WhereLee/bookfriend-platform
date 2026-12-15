package com.bookfriend.foundation.core.catalog;

import com.bookfriend.foundation.catalog.domain.Book;
import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.CatalogExceptions;
import com.bookfriend.foundation.catalog.service.CatalogService;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.core.auth.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api")
public class CatalogController {

    private final CatalogService catalog;
    private final ProductService products;
    private final CatalogCache cache;

    public CatalogController(CatalogService catalog, ProductService products, CatalogCache cache) {
        this.catalog = catalog;
        this.products = products;
        this.cache = cache;
    }

    @GetMapping("/catalog/books")
    public List<BookView> books(Authentication authentication) {
        long userId = CurrentUser.id(authentication);
        return cache.booksByOwner(userId, () -> catalog.listBooks(userId))
                .stream().map(BookView::from).toList();
    }

    @PostMapping(value = "/catalog/books", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<BookView> upload(@RequestParam("file") MultipartFile file,
                                           Authentication authentication) throws IOException {
        long userId = CurrentUser.id(authentication);
        Book book = catalog.upload(userId, file.getOriginalFilename(), file.getInputStream());
        cache.evictOwnerBooks(userId);
        cache.evictBook(book.id());
        return ResponseEntity.status(HttpStatus.CREATED).body(BookView.from(book));
    }

    @GetMapping("/catalog/books/{id}")
    public BookView book(@PathVariable long id, Authentication authentication) {
        long userId = CurrentUser.id(authentication);
        Book book = cache.book(id, () -> catalog.bookOwnerOf(id));
        if (book.ownerUserId() != userId) {
            throw new CatalogExceptions.BookNotFoundException();
        }
        return BookView.from(book);
    }

    @GetMapping("/catalog/products")
    public List<ProductView> products() {
        return cache.activeProducts(products::listActive).stream().map(ProductView::from).toList();
    }

    @GetMapping("/catalog/products/{id}")
    public ProductView product(@PathVariable long id) {
        return ProductView.from(products.getActive(id));
    }

    @GetMapping("/admin/products")
    public List<ProductView> adminProducts() {
        return products.listAll().stream().map(ProductView::from).toList();
    }

    @PostMapping("/admin/products")
    public ResponseEntity<ProductView> createProduct(@Valid @RequestBody CreateProductRequest body) {
        Product product = products.create(body.sku(), body.name(), body.tokenAmount(), body.priceCents());
        cache.evictActiveProducts();
        return ResponseEntity.status(HttpStatus.CREATED).body(ProductView.from(product));
    }

    @PatchMapping("/admin/products/{id}")
    public ProductView updateProduct(@PathVariable long id, @Valid @RequestBody UpdateProductRequest body) {
        Product product = products.update(id, body.name(), body.priceCents(), body.status());
        cache.evictActiveProducts();
        return ProductView.from(product);
    }

    public record CreateProductRequest(
            @NotBlank @Size(max = 64) String sku,
            @NotBlank @Size(max = 100) String name,
            @Min(1) long tokenAmount,
            @Min(1) long priceCents) {
    }

    public record UpdateProductRequest(
            @Size(max = 100) String name,
            @Min(1) Long priceCents,
            @Size(max = 16) String status) {
    }

    public record BookView(long id, String title, String status, LocalDateTime createdAt) {
        static BookView from(Book book) {
            return new BookView(book.id(), book.title(), book.status().name(), book.createdAt());
        }
    }

    public record ProductView(long id, String sku, String name, String kind, long tokenAmount,
                              long priceCents, String status, LocalDateTime createdAt,
                              LocalDateTime updatedAt) {
        static ProductView from(Product product) {
            return new ProductView(product.id(), product.sku(), product.name(),
                    product.kind().name(), product.tokenAmount(), product.priceCents(),
                    product.status().name(), product.createdAt(), product.updatedAt());
        }
    }
}
