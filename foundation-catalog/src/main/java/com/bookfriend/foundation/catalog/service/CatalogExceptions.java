package com.bookfriend.foundation.catalog.service;

public final class CatalogExceptions {

    private CatalogExceptions() {
    }

    public static class BookNotFoundException extends RuntimeException {
        public BookNotFoundException() {
            super("书不存在");
        }
    }

    public static class InvalidUploadException extends RuntimeException {
        public InvalidUploadException(String message) {
            super(message);
        }
    }

    public static class UploadTooLargeException extends RuntimeException {
        public UploadTooLargeException() {
            super("文件超过 80MB 上限");
        }
    }

    public static class ProductConflictException extends RuntimeException {
        public ProductConflictException(String message) {
            super(message);
        }
    }

    public static class ProductNotFoundException extends RuntimeException {
        public ProductNotFoundException() {
            super("商品不存在或已下架");
        }
    }

    public static class SessionOwnerConflictException extends RuntimeException {
        public SessionOwnerConflictException() {
            super("会话归属已存在");
        }
    }
}
