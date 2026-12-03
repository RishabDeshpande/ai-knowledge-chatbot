package com.company.chatbot.evaluation;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface EvalRunRepository extends JpaRepository<EvalRun, String> {

    List<EvalRun> findAllByOrderByCreatedAtDesc(Pageable page);

    boolean existsByStatus(String status);

    @Modifying
    @Transactional
    @Query("UPDATE EvalRun r SET r.status = :to, r.error = :error WHERE r.status = :from")
    int updateStatus(String from, String to, String error);
}
