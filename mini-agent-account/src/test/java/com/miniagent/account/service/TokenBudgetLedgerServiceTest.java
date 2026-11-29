package com.miniagent.account.service;

import com.miniagent.account.config.PasswordEncoderConfig;
import com.miniagent.account.entity.*;
import com.miniagent.account.repository.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

@DataJpaTest
@Import(TokenBudgetLedgerService.class)
@TestPropertySource(properties={"spring.jpa.hibernate.ddl-auto=create-drop","spring.flyway.enabled=false"})
class TokenBudgetLedgerServiceTest {
    @Autowired TokenBudgetLedgerService ledger;
    @Autowired UserRepository users;
    @Autowired TenantRepository tenants;
    @Autowired PlatformTransactionManager transactions;
    @Autowired MembershipUsageEventRepository events;
    @Autowired UserLlmCallUsageRepository details;

    private long user(long limit) {
        Tenant tenant=new Tenant();tenant.setSlug("budget-"+System.nanoTime());tenant.setName("Budget");
        tenant=tenants.saveAndFlush(tenant);
        User user=new User();user.setUsername("u"+System.nanoTime());user.setPasswordHash("unused");
        user.setTenantId(tenant.getId());user.setDailyTokenLimitOverride(limit);
        return users.saveAndFlush(user).getId();
    }

    @Test void reserveSettleAndDuplicateSettlementAreAtomic() {
        long user=user(100);
        ledger.reserve(user,"request-a",80);
        assertThat(ledger.balance(user).remainingTokens()).isEqualTo(20);
        ledger.settle(user,"request-a",35);ledger.settle(user,"request-a",35);
        assertThat(ledger.balance(user).usedTokens()).isEqualTo(35);
        assertThat(ledger.balance(user).reservedTokens()).isZero();
        assertThat(ledger.balance(user).remainingTokens()).isEqualTo(65);
        assertThatThrownBy(()->ledger.settle(user,"request-a",36)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void failedAttemptReleasesAndTombstoneRejectsLateReserve() {
        long user=user(100);
        ledger.reserve(user,"failed",80);ledger.release(user,"failed",false);ledger.release(user,"failed",false);
        assertThat(ledger.balance(user).remainingTokens()).isEqualTo(100);
        ledger.release(user,"late",false);
        assertThatThrownBy(()->ledger.reserve(user,"late",80)).isInstanceOf(RuntimeException.class);
        assertThat(ledger.balance(user).reservedTokens()).isZero();
    }

    @Test void uncertainAttemptRemainsHeldUntilAuditedReconciliation() {
        long user=user(100);
        ledger.reserve(user,"uncertain",80);ledger.release(user,"uncertain",true);
        assertThat(ledger.balance(user).reservedTokens()).isEqualTo(80);
        ledger.reconcile(user,"uncertain",25,"system-admin:1","provider request log confirms 25 tokens");
        assertThat(ledger.balance(user).usedTokens()).isEqualTo(25);
        assertThat(ledger.balance(user).reservedTokens()).isZero();
    }

    @Test void administratorOverrideImmediatelyChangesAvailableQuota() {
        long user=user(100);
        ledger.reserve(user,"in-flight",80);
        ledger.updateOverride(user,50L);
        assertThat(ledger.balance(user).remainingTokens()).isZero();
        assertThatThrownBy(()->ledger.reserve(user,"next",1)).isInstanceOf(RuntimeException.class);
    }

    @Test void lateLegacyUsageAndBudgetedStatisticsNeverDebitTwice() {
        long user=user(1000);
        ledger.reserve(user,"new-model",100);ledger.settle(user,"new-model",35);
        event(user,"new-stats",35,true);
        assertThat(ledger.balance(user).usedTokens()).isEqualTo(35);
        event(user,"legacy-report",20,false);
        assertThat(ledger.balance(user).usedTokens()).isEqualTo(55);
        assertThat(ledger.balance(user).usedTokens()).isEqualTo(55);
        var detail=new UserLlmCallUsage();detail.setUserId(user);detail.setRequestId("old-detail");detail.setTotalTokens(20);
        details.saveAndFlush(detail);
        // The old aggregate event and detailed event describe the same legacy population.
        assertThat(ledger.balance(user).usedTokens()).isEqualTo(55);
        var budgetedDetail=new UserLlmCallUsage();budgetedDetail.setUserId(user);budgetedDetail.setRequestId("new-detail");
        budgetedDetail.setTotalTokens(35);budgetedDetail.setBudgeted(true);details.saveAndFlush(budgetedDetail);
        assertThat(ledger.balance(user).usedTokens()).isEqualTo(55);
    }

    @Test void administratorCanFindReconcileAndAuditUncertainRequestsIdempotently() {
        long user=user(100);ledger.reserve(user,"inspect",80);ledger.release(user,"inspect",true);
        var pending=ledger.pending(user);
        assertThat(pending).singleElement().satisfies(row->{assertThat(row.requestId()).isEqualTo("inspect");
            assertThat(row.status()).isEqualTo("UNCERTAIN");assertThat(row.createdAt()).isNotNull();
            assertThat(row.ageSeconds()).isNotNegative();});
        ledger.reconcile(user,"inspect",0,"admin:1","provider log confirms request was not processed");
        ledger.reconcile(user,"inspect",0,"admin:1","duplicate submission");
        assertThat(ledger.pending(user)).isEmpty();
        assertThat(ledger.audit(user,"inspect")).singleElement().satisfies(row->{
            assertThat(row.getActor()).isEqualTo("admin:1");assertThat(row.getActualTokens()).isZero();
            assertThat(row.getPreviousStatus()).isEqualTo("UNCERTAIN");});
        assertThat(ledger.balance(user).remainingTokens()).isEqualTo(100);
        assertThatThrownBy(()->ledger.reconcile(user,"inspect",1,"admin:1","changed amount"))
                .isInstanceOf(IllegalStateException.class);
    }

    private void event(long user,String id,long tokens,boolean budgeted) {
        var row=new MembershipUsageEvent();row.setUserId(user);row.setEventId(id);row.setPlanCode("free");
        row.setInputTokens(tokens);row.setBudgeted(budgeted);
        row.setReportedAt(java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai")));
        events.saveAndFlush(row);
    }

    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void concurrentDevicesCannotReserveMoreThanDailyLimit() throws Exception {
        long user=new TransactionTemplate(transactions).execute(s->user(100));
        var pool=Executors.newFixedThreadPool(2);var start=new CountDownLatch(1);
        AtomicInteger accepted=new AtomicInteger();
        try {
            Callable<Void> task=()->{start.await();try{ledger.reserve(user,"race-"+Thread.currentThread().getId(),60);
                accepted.incrementAndGet();}catch(RuntimeException overQuota){}return null;};
            var first=pool.submit(task);var second=pool.submit(task);start.countDown();
            first.get(10,TimeUnit.SECONDS);second.get(10,TimeUnit.SECONDS);
            assertThat(accepted.get()).isEqualTo(1);
            assertThat(ledger.balance(user).reservedTokens()).isEqualTo(60);
        }finally{pool.shutdownNow();}
    }
}
