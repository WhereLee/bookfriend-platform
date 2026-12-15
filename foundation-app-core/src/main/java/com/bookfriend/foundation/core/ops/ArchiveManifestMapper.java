package com.bookfriend.foundation.core.ops;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ArchiveManifestMapper {

    @Insert("""
            INSERT INTO common_archive_manifests
                (archive_type, file_path, row_count, sha256, size_bytes, created_at)
            VALUES
                (#{archiveType}, #{filePath}, #{rowCount}, #{sha256}, #{sizeBytes}, #{now})
            """)
    void insert(@Param("archiveType") String archiveType,
                @Param("filePath") String filePath,
                @Param("rowCount") long rowCount,
                @Param("sha256") String sha256,
                @Param("sizeBytes") long sizeBytes,
                @Param("now") LocalDateTime now);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();

    @Select("SELECT id, archive_type AS archiveType, file_path AS filePath," +
            " row_count AS rowCount, sha256, size_bytes AS sizeBytes, created_at AS createdAt" +
            " FROM common_archive_manifests WHERE id = #{id}")
    ArchiveManifest findById(@Param("id") long id);

    @Select("<script>SELECT id, archive_type AS archiveType, file_path AS filePath," +
            " row_count AS rowCount, sha256, size_bytes AS sizeBytes, created_at AS createdAt" +
            " FROM common_archive_manifests WHERE 1 = 1" +
            "<if test='type != null'> AND archive_type = #{type}</if>" +
            " ORDER BY id DESC LIMIT #{limit}</script>")
    List<ArchiveManifest> list(@Param("type") String type, @Param("limit") int limit);
}
