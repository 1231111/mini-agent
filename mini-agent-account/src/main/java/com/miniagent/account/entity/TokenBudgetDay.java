package com.miniagent.account.entity;

import jakarta.persistence.*;
import lombok.Data;
import java.time.LocalDate;

/** Authoritative used and in-flight tokens; all mutations hold the owning user row lock. */
@Entity @Data
@Table(name="account_token_budget_days", uniqueConstraints=@UniqueConstraint(name="uk_budget_user_day", columnNames={"user_id","usage_day"}))
public class TokenBudgetDay {
    @Column(name="legacy_tokens",nullable=false) private long legacyTokens;
    @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
    @Column(name="user_id",nullable=false) private Long userId;
    @Column(name="usage_day",nullable=false) private LocalDate usageDay;
    @Column(name="used_tokens",nullable=false) private long usedTokens;
    @Column(name="reserved_tokens",nullable=false) private long reservedTokens;
}
