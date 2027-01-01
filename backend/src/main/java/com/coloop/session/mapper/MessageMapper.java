package com.coloop.session.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.coloop.session.model.MessageEntity;
import com.coloop.session.model.SearchQuery;

@Mapper
public interface MessageMapper {
    int nextSeq(@Param("sessionId") String sessionId);

    int insert(MessageEntity message);

    int insertFts(@Param("rowid") long rowid, @Param("text") String text);

    int deleteFtsOfSession(@Param("sessionId") String sessionId);

    List<String> contentsOf(@Param("sessionId") String sessionId);

    List<MessageEntity> search(SearchQuery query);

    int countFtsTable();

    void createFts(@Param("tokenizer") String tokenizer);

    void probeTokenizer(@Param("tokenizer") String tokenizer);

    void dropProbe();
}
