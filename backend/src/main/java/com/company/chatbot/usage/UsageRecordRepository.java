package com.company.chatbot.usage;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

public interface UsageRecordRepository extends JpaRepository<UsageRecord, Long> {

    @Query("select coalesce(sum(u.totalTokens), 0) from UsageRecord u where u.userId = :userId and u.createdAt >= :since")
    long sumTokensSince(@Param("userId") String userId, @Param("since") Instant since);

    @Query("select coalesce(sum(u.estimatedCost), 0) from UsageRecord u where u.userId = :userId and u.createdAt >= :since")
    double sumCostSince(@Param("userId") String userId, @Param("since") Instant since);

    List<UsageRecord> findByUserIdOrderByIdDesc(String userId, Pageable pageable);

    List<UsageRecord> findAllByOrderByIdDesc(Pageable pageable);

    List<UsageRecord> findByUserId(String userId);

    List<UsageRecord> findByConversationIdOrderByIdAsc(String conversationId);
}
