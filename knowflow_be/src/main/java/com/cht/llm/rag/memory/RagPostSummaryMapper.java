package com.cht.llm.rag.memory;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface RagPostSummaryMapper {

    RagPostSummary findDocumentSummary(@Param("postId") long postId);

    void deleteByPostId(@Param("postId") long postId);

    void deleteByPostIdAndType(@Param("postId") long postId, @Param("summaryType") String summaryType);

    void upsert(RagPostSummary summary);
}
