package com.bookfriend.foundation.catalog.persistence;

import com.bookfriend.foundation.catalog.domain.Book;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface BookMapper {

    String COLUMNS = """
            id, owner_user_id AS ownerUserId, title, source, upload_id AS uploadId,
            status, parser_job_id AS parserJobId, fingerprint, created_at AS createdAt
            """;

    @Insert("""
            INSERT INTO cat_books
                (owner_user_id, title, source, upload_id, status, fingerprint, created_at)
            VALUES
                (#{ownerUserId}, #{title}, #{source}, #{uploadId}, #{status}, #{fingerprint}, #{now})
            """)
    void insert(
            @Param("ownerUserId") long ownerUserId,
            @Param("title") String title,
            @Param("source") String source,
            @Param("uploadId") long uploadId,
            @Param("status") String status,
            @Param("fingerprint") String fingerprint,
            @Param("now") LocalDateTime now);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();

    @Select("SELECT " + COLUMNS + " FROM cat_books WHERE id = #{id}")
    Book findById(long id);

    @Select("SELECT " + COLUMNS + " FROM cat_books WHERE upload_id = #{uploadId} LIMIT 1")
    Book findByUploadId(long uploadId);

    @Select("SELECT " + COLUMNS + " FROM cat_books WHERE upload_id = #{uploadId} LIMIT 1 FOR UPDATE")
    Book lockByUploadId(long uploadId);

    @Select("SELECT " + COLUMNS
            + " FROM cat_books WHERE owner_user_id = #{userId} ORDER BY created_at DESC, id DESC")
    List<Book> listByOwner(long userId);
}
