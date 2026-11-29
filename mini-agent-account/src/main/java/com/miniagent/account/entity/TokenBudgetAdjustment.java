package com.miniagent.account.entity;
import jakarta.persistence.*;
import lombok.Data;
import java.time.LocalDateTime;
/** Append-only manual reconciliation evidence. */
@Entity @Data @Table(name="account_token_adjustments")
public class TokenBudgetAdjustment {
    @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
    @Column(name="user_id",nullable=false) private Long userId;
    @Column(name="request_id",nullable=false,length=128) private String requestId;
    @Column(name="previous_status",nullable=false,length=16) private String previousStatus;
    @Column(name="actual_tokens",nullable=false) private long actualTokens;
    @Column(nullable=false,length=128) private String actor;
    @Column(nullable=false,length=1000) private String reason;
    @Column(name="created_at",nullable=false) private LocalDateTime createdAt;
}
