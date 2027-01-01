package com.bookfriend.gateway.support.mapper;

import com.bookfriend.gateway.support.model.KbArticleRow;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** Knowledge base articles for reader self-service and ops authoring. */
@Mapper
public interface KbArticleMapper {

    int insert(KbArticleRow row);

    KbArticleRow selectById(@Param("id") long id);

    KbArticleRow selectBySlug(@Param("slug") String slug);

    List<KbArticleRow> listAll();

    List<KbArticleRow> listPublished();

    int updateArticle(KbArticleRow row);

    int addFeedback(@Param("id") long id, @Param("helpful") boolean helpful);

    int removeFeedback(@Param("id") long id, @Param("helpful") boolean helpful);
}
