package com.miniagent.account.entity;

import jakarta.persistence.*;
import lombok.Data;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** Durable idempotency key and immutable owner/day for a single provider attempt. */
@Entity @Data
@Table(name="account_token_reservations", uniqueConstraints=@UniqueConstraint(name="uk_budget_user_request", columnNames={"user_id","request_id"}))
public class TokenBudgetReservation {
    public enum Status { RESERVED, SETTLED, RELEASED, UNCERTAIN }
    @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
    @Column(name="user_id",nullable=false) private Long userId;
    @Column(name="request_id",nullable=false,length=128) private String requestId;
    @Column(name="usage_day",nullable=false) private LocalDate usageDay;
    @Column(name="reserved_tokens",nullable=false) private long reservedTokens;
    @Column(name="actual_tokens",nullable=false) private long actualTokens;
    @Enumerated(EnumType.STRING) @Column(nullable=false,length=16) private Status status;
    /** Time at which the reservation first entered the ledger; used for ageing and operator triage. */
    @Column(name="created_at",nullable=false) private LocalDateTime createdAt;
}
