package com.bookfriend.foundation.account.persistence;

import com.bookfriend.foundation.account.domain.User;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface UserMapper {

    String COLUMNS = """
            id, username, password_hash AS passwordHash, display_name AS displayName,
            role, status, must_change_password AS mustChangePassword,
            last_login_at AS lastLoginAt, created_at AS createdAt, updated_at AS updatedAt,
            token_version AS tokenVersion
            """;

    @Select("SELECT " + COLUMNS + " FROM acct_users WHERE username = #{username}")
    User findByUsername(String username);

    @Select("SELECT " + COLUMNS + " FROM acct_users WHERE id = #{id}")
    User findById(long id);

    @Select("SELECT COUNT(*) FROM acct_users WHERE role = 'ADMIN'")
    int countAdmins();

    @Select("SELECT COUNT(*) FROM acct_users WHERE role = 'ADMIN' AND status = 'ACTIVE'")
    int countActiveAdmins();

    @Select("SELECT " + COLUMNS + """
             FROM acct_users
            WHERE role = 'ADMIN' AND status = 'ACTIVE'
            ORDER BY id FOR UPDATE
            """)
    List<User> lockActiveAdmins();

    @Insert("""
            INSERT INTO acct_users
                (username, password_hash, display_name, role, status, must_change_password, created_at, updated_at)
            VALUES
                (#{username}, #{passwordHash}, #{displayName}, #{role}, #{status}, #{mustChangePassword}, #{now}, #{now})
            """)
    void insert(
            @Param("username") String username,
            @Param("passwordHash") String passwordHash,
            @Param("displayName") String displayName,
            @Param("role") String role,
            @Param("status") String status,
            @Param("mustChangePassword") boolean mustChangePassword,
            @Param("now") LocalDateTime now);

    @Select("<script>SELECT " + COLUMNS + " FROM acct_users WHERE 1 = 1"
            + "<if test='username != null'> AND username LIKE CONCAT('%', #{username}, '%')</if>"
            + "<if test='role != null'> AND role = #{role}</if>"
            + "<if test='status != null'> AND status = #{status}</if>"
            + " ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<User> searchAdmin(@Param("username") String username, @Param("role") String role,
                           @Param("status") String status, @Param("limit") int limit,
                           @Param("offset") long offset);

    @Select("<script>SELECT COUNT(*) FROM acct_users WHERE 1 = 1"
            + "<if test='username != null'> AND username LIKE CONCAT('%', #{username}, '%')</if>"
            + "<if test='role != null'> AND role = #{role}</if>"
            + "<if test='status != null'> AND status = #{status}</if>"
            + "</script>")
    long countAdmin(@Param("username") String username, @Param("role") String role,
                    @Param("status") String status);

    @Update("""
            UPDATE acct_users
               SET display_name = #{displayName}, role = #{role}, status = #{status}, updated_at = #{now}
             WHERE id = #{id}
            """)
    int updateAdmin(@Param("id") long id, @Param("displayName") String displayName,
                    @Param("role") String role, @Param("status") String status,
                    @Param("now") LocalDateTime now);

    @Update("UPDATE acct_users SET last_login_at = #{now}, updated_at = #{now} WHERE id = #{id}")
    void touchLastLogin(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE acct_users
               SET password_hash = #{passwordHash}, must_change_password = #{mustChangePassword},
                   token_version = token_version + 1, updated_at = #{now}
             WHERE id = #{id}
            """)
    void updatePassword(
            @Param("id") long id,
            @Param("passwordHash") String passwordHash,
            @Param("mustChangePassword") boolean mustChangePassword,
            @Param("now") LocalDateTime now);

    @Update("""
            UPDATE acct_users
               SET token_version = token_version + 1, updated_at = #{now}
             WHERE id = #{id}
            """)
    void incrementTokenVersion(@Param("id") long id, @Param("now") LocalDateTime now);

    default Optional<User> findOptionalByUsername(String username) {
        return Optional.ofNullable(findByUsername(username));
    }
}
