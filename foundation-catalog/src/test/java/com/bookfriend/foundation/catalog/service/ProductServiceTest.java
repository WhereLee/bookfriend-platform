package com.bookfriend.foundation.catalog.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.domain.ProductKind;
import com.bookfriend.foundation.catalog.domain.ProductStatus;
import com.bookfriend.foundation.catalog.persistence.ProductMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ProductServiceTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);

    private ProductMapper products;
    private ProductService service;

    @BeforeEach
    void setUp() {
        products = mock(ProductMapper.class);
        service = new ProductService(products, CLOCK);
    }

    @Test
    void updateChangesOnlyProvidedFields() {
        Product current = product(1L, "旧包", 100, ProductStatus.ACTIVE);
        Product updated = product(1L, "新包", 120, ProductStatus.INACTIVE);
        when(products.lockById(1L)).thenReturn(current);
        when(products.findById(1L)).thenReturn(updated);

        Product result = service.update(1L, "新包", 120L, "inactive");

        assertEquals("新包", result.name());
        assertEquals(120, result.priceCents());
        assertEquals(ProductStatus.INACTIVE, result.status());
        verify(products).update(eq(1L), eq("新包"), eq(120L), eq("INACTIVE"), any());
    }

    @Test
    void updateRejectsInvalidValuesWithoutWriting() {
        when(products.lockById(1L)).thenReturn(product(1L, "旧包", 100, ProductStatus.ACTIVE));
        assertThrows(CatalogExceptions.ProductConflictException.class,
                () -> service.update(1L, null, 0L, null));
        assertThrows(CatalogExceptions.ProductConflictException.class,
                () -> service.update(1L, null, null, "UNKNOWN"));
        assertThrows(CatalogExceptions.ProductConflictException.class,
                () -> service.update(1L, null, null, null));
        verify(products, never()).update(anyLong(), any(), anyLong(), any(), any());
    }

    @Test
    void getActiveRejectsInactiveProduct() {
        when(products.findById(2L)).thenReturn(product(2L, "下架包", 100, ProductStatus.INACTIVE));
        assertThrows(CatalogExceptions.ProductNotFoundException.class, () -> service.getActive(2L));
    }

    private static Product product(long id, String name, long priceCents, ProductStatus status) {
        return new Product(id, "sku-" + id, name, ProductKind.TOKEN_PACK, 1000, priceCents,
                status, 0, NOW, NOW);
    }
}
