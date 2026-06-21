package com.cht.llm.rag.memory;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface RagMemoryMapper {

    RagConversation findConversationForUser(@Param("id") long id,
                                            @Param("userId") long userId,
                                            @Param("postId") long postId);

    void insertConversation(RagConversation conversation);

    Integer nextSequenceNo(@Param("conversationId") long conversationId);

    void insertMessage(RagMessage message);

    List<RagMessage> listRecentMessages(@Param("conversationId") long conversationId,
                                        @Param("limit") int limit);

    int countMessages(@Param("conversationId") long conversationId);

    RagConversationSummary findSummary(@Param("conversationId") long conversationId);

    void upsertSummary(RagConversationSummary summary);

    void insertUserMemory(RagUserMemory memory);

    List<RagUserMemory> listRecentUserMemories(@Param("userId") long userId,
                                               @Param("limit") int limit);

    List<RagUserMemory> listRecentUserMemoriesByType(@Param("userId") long userId,
                                                     @Param("type") String type,
                                                     @Param("limit") int limit);
}
