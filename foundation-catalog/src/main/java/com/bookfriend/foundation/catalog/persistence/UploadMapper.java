package com.bookfriend.foundation.catalog.persistence;

import com.bookfriend.foundation.catalog.domain.Upload;
import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface UploadMapper {

    String COLUMNS = """
            id, owner_user_id AS ownerUserId, original_name AS originalName, sha256,
            size_bytes AS sizeBytes, storage_key AS storageKey, status, created_at AS createdAt
            """;

    @Insert("""
            INSERT INTO cat_uploads
                (owner_user_id, original_name, sha256, size_bytes, storage_key, status, created_at)
            VALUES
                (#{ownerUserId}, #{originalName}, #{sha256}, #{sizeBytes}, #{storageKey}, #{status}, #{now})
            """)
    void insert(
            @Param("ownerUserId") long ownerUserId,
            @Param("originalName") String originalName,
            @Param("sha256") String sha256,
            @Param("sizeBytes") long sizeBytes,
            @Param("storageKey") String storageKey,
            @Param("status") String status,
            @Param("now") LocalDateTime now);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();

    @Select("SELECT " + COLUMNS + " FROM cat_uploads WHERE id = #{id}")
    Upload findById(long id);

    @Select("SELECT " + COLUMNS
            + " FROM cat_uploads WHERE owner_user_id = #{userId} AND sha256 = #{sha256} LIMIT 1")
    Upload findByOwnerAndSha(@Param("userId") long userId, @Param("sha256") String sha256);

    @Select("SELECT " + COLUMNS
            + " FROM cat_uploads WHERE owner_user_id = #{userId} AND sha256 = #{sha256} LIMIT 1 FOR UPDATE")
    Upload lockByOwnerAndSha(@Param("userId") long userId, @Param("sha256") String sha256);
}
