package com.bookfriend.foundation.core.catalog;

import com.bookfriend.foundation.catalog.domain.Book;
import com.bookfriend.foundation.catalog.domain.Product;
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

    public CatalogController(CatalogService catalog, ProductService products) {
        this.catalog = catalog;
        this.products = products;
    }

    @GetMapping("/catalog/books")
    public List<BookView> books(Authentication authentication) {
        return catalog.listBooks(CurrentUser.id(authentication)).stream().map(BookView::from).toList();
    }

    @PostMapping(value = "/catalog/books", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<BookView> upload(@RequestParam("file") MultipartFile file,
                                           Authentication authentication) throws IOException {
        Book book = catalog.upload(CurrentUser.id(authentication),
                file.getOriginalFilename(), file.getInputStream());
        return ResponseEntity.status(HttpStatus.CREATED).body(BookView.from(book));
    }

    @GetMapping("/catalog/books/{id}")
    public BookView book(@PathVariable long id, Authentication authentication) {
        return BookView.from(catalog.getOwnedBook(CurrentUser.id(authentication), id));
    }

    @GetMapping("/catalog/products")
    public List<ProductView> products() {
        return products.listActive().stream().map(ProductView::from).toList();
    }

    @PostMapping("/admin/products")
    public ResponseEntity<ProductView> createProduct(@Valid @RequestBody CreateProductRequest body) {
        Product product = products.create(body.sku(), body.name(), body.tokenAmount(), body.priceCents());
        return ResponseEntity.status(HttpStatus.CREATED).body(ProductView.from(product));
    }

    public record CreateProductRequest(
            @NotBlank @Size(max = 64) String sku,
            @NotBlank @Size(max = 100) String name,
            @Min(1) long tokenAmount,
            @Min(1) long priceCents) {
    }

    public record BookView(long id, String title, String status, LocalDateTime createdAt) {
        static BookView from(Book book) {
            return new BookView(book.id(), book.title(), book.status().name(), book.createdAt());
        }
    }

    public record ProductView(long id, String sku, String name, long tokenAmount, long priceCents) {
        static ProductView from(Product product) {
            return new ProductView(product.id(), product.sku(), product.name(),
                    product.tokenAmount(), product.priceCents());
        }
    }
}
