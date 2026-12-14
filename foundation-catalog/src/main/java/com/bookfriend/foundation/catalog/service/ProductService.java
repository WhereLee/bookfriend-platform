package com.bookfriend.foundation.catalog.service;

import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.domain.ProductKind;
import com.bookfriend.foundation.catalog.domain.ProductStatus;
import com.bookfriend.foundation.catalog.persistence.ProductMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProductService {

    private static final Pattern SKU = Pattern.compile("^[A-Za-z0-9_-]{2,64}$");

    private final ProductMapper products;
    private final Clock clock;

    public ProductService(ProductMapper products, Clock clock) {
        this.products = products;
        this.clock = clock;
    }

    @Transactional
    public Product create(String sku, String name, long tokenAmount, long priceCents) {
        if (sku == null || !SKU.matcher(sku).matches()) {
            throw new CatalogExceptions.ProductConflictException("SKU 不合法");
        }
        if (name == null || name.isBlank() || name.length() > 100) {
            throw new CatalogExceptions.ProductConflictException("商品名不合法");
        }
        if (tokenAmount <= 0 || priceCents <= 0) {
            throw new CatalogExceptions.ProductConflictException("token 数与价格必须为正");
        }
        try {
            products.insert(sku, name.trim(), ProductKind.TOKEN_PACK.name(), tokenAmount, priceCents,
                    ProductStatus.ACTIVE.name(), LocalDateTime.now(clock));
        } catch (DuplicateKeyException error) {
            throw new CatalogExceptions.ProductConflictException("SKU 已存在");
        }
        return products.findById(products.lastInsertId());
    }

    public List<Product> listActive() {
        return products.listActive();
    }

    public Product findActive(long id) {
        Product product = products.findById(id);
        return product != null && product.status() == ProductStatus.ACTIVE ? product : null;
    }
}
