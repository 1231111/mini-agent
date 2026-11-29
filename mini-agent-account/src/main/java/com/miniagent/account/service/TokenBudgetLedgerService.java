package com.miniagent.account.service;

import com.miniagent.account.entity.*;
import com.miniagent.account.repository.*;
import com.miniagent.common.ErrorCode;
import com.miniagent.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.Duration;
import java.util.List;

/** Account-service authority for reserve/settle/release, serialized across devices and replicas. */
@Service
public class TokenBudgetLedgerService {
    private final UserRepository users;
    private final MembershipPlanRepository plans;
    private final UserDailyUsageRepository legacyDaily;
    private final MembershipUsageEventRepository legacyEvents;
    private final TokenBudgetDayRepository days;
    private final TokenBudgetReservationRepository reservations;
    private final ZoneId zone;
    @org.springframework.beans.factory.annotation.Autowired
    private TokenBudgetAdjustmentRepository adjustments;
    @org.springframework.beans.factory.annotation.Autowired
    private UserLlmCallUsageRepository legacyDetails;
    public record Balance(long limitTokens,long usedTokens,long reservedTokens,long remainingTokens) {}
    public record Receipt(String requestId,String status,long reservedTokens,long actualTokens) {}
    public record ReservationView(Long userId,String requestId,String status,long reservedTokens,
            long actualTokens,LocalDate usageDay,LocalDateTime createdAt,long ageSeconds) {}

    public TokenBudgetLedgerService(UserRepository users, MembershipPlanRepository plans,
            UserDailyUsageRepository legacyDaily,MembershipUsageEventRepository legacyEvents,
            TokenBudgetDayRepository days,TokenBudgetReservationRepository reservations,
            @Value("${agent.quota.zone-id:Asia/Shanghai}") String zone) {
        this.users=users;this.plans=plans;this.legacyDaily=legacyDaily;this.legacyEvents=legacyEvents;
        this.days=days;this.reservations=reservations;this.zone=ZoneId.of(zone);
    }

    @Transactional
    public Balance balance(Long userId) {
        User user=owner(userId);
        TokenBudgetDay day=day(userId,LocalDate.now(zone));
        long limit=limit(user);
        return new Balance(limit,day.getUsedTokens(),day.getReservedTokens(),
                limit==0?-1:Math.max(0,limit-day.getUsedTokens()-day.getReservedTokens()));
    }

    @Transactional
    public Receipt reserve(Long userId,String requestId,long tokens) {
        requireRequest(requestId);
        if(tokens<=0) throw new IllegalArgumentException("reserved tokens must be positive");
        User user=owner(userId);
        var existing=reservations.findByUserIdAndRequestId(userId,requestId);
        if(existing.isPresent()) {
            var row=existing.get();
            if(row.getReservedTokens()!=tokens) throw new IllegalArgumentException("reservation payload changed");
            if(row.getStatus()!=TokenBudgetReservation.Status.RESERVED)
                throw new IllegalStateException("provider attempt has already ended; use a new requestId");
            return receipt(row);
        }
        TokenBudgetDay day=day(userId,LocalDate.now(zone));
        long limit=limit(user);
        long occupied=Math.addExact(day.getUsedTokens(),day.getReservedTokens());
        if(limit>0 && (occupied>=limit || tokens>limit-occupied))
            throw new BusinessException(ErrorCode.CONFIG_INVALID,"Token 额度不足：本次需要预占 "+tokens+"，剩余 "+Math.max(0,limit-occupied));
        day.setReservedTokens(Math.addExact(day.getReservedTokens(),tokens));
        days.save(day);
        TokenBudgetReservation row=new TokenBudgetReservation();
        row.setUserId(userId);row.setRequestId(requestId);row.setUsageDay(day.getUsageDay());
        row.setReservedTokens(tokens);row.setStatus(TokenBudgetReservation.Status.RESERVED);
        row.setCreatedAt(LocalDateTime.now(zone));
        return receipt(reservations.save(row));
    }

    @Transactional
    public Receipt settle(Long userId,String requestId,long actualTokens) {
        requireRequest(requestId);
        if(actualTokens<0) throw new IllegalArgumentException("actual tokens must be nonnegative");
        existingOwner(userId);
        var row=reservation(userId,requestId);
        if(row.getStatus()==TokenBudgetReservation.Status.SETTLED) {
            if(row.getActualTokens()!=actualTokens) throw new IllegalArgumentException("settlement payload changed");
            return receipt(row);
        }
        if(row.getStatus()==TokenBudgetReservation.Status.RELEASED)
            throw new IllegalStateException("released reservation cannot be settled");
        TokenBudgetDay day=day(userId,row.getUsageDay());
        day.setReservedTokens(Math.subtractExact(day.getReservedTokens(),row.getReservedTokens()));
        // A misbehaving provider must never make actual usage disappear merely because it exceeded its cap.
        day.setUsedTokens(Math.addExact(day.getUsedTokens(),actualTokens));
        days.save(day);row.setActualTokens(actualTokens);row.setStatus(TokenBudgetReservation.Status.SETTLED);
        return receipt(reservations.save(row));
    }

    @Transactional
    public Receipt release(Long userId,String requestId,boolean uncertain) {
        requireRequest(requestId);existingOwner(userId);
        var existing=reservations.findByUserIdAndRequestId(userId,requestId);
        if(existing.isEmpty()) {
            // Cancellation can race a delayed reserve RPC. A tombstone prevents that late reserve from reopening it.
            TokenBudgetReservation absent=new TokenBudgetReservation();
            absent.setUserId(userId);absent.setRequestId(requestId);absent.setUsageDay(LocalDate.now(zone));
            absent.setCreatedAt(LocalDateTime.now(zone));
            absent.setStatus(TokenBudgetReservation.Status.RELEASED);
            return receipt(reservations.save(absent));
        }
        var row=existing.get();
        if(row.getStatus()==TokenBudgetReservation.Status.SETTLED || row.getStatus()==TokenBudgetReservation.Status.RELEASED)
            return receipt(row);
        if(uncertain) { row.setStatus(TokenBudgetReservation.Status.UNCERTAIN);return receipt(reservations.save(row)); }
        TokenBudgetDay day=day(userId,row.getUsageDay());
        day.setReservedTokens(Math.subtractExact(day.getReservedTokens(),row.getReservedTokens()));
        days.save(day);row.setStatus(TokenBudgetReservation.Status.RELEASED);
        return receipt(reservations.save(row));
    }

    @Transactional
    public void updateOverride(Long userId,Long override) {
        if(override!=null && override<0) throw new IllegalArgumentException("limit must be nonnegative");
        User user=owner(userId);user.setDailyTokenLimitOverride(override);users.save(user);
    }

    @Transactional
    public Receipt reconcile(Long userId,String requestId,long actualTokens,String actor,String reason) {
        requireRequest(requestId);
        if(actualTokens<0 || actor==null || actor.isBlank() || actor.length()>128
                || reason==null || reason.isBlank() || reason.length()>1000)
            throw new IllegalArgumentException("核对必须包含非负用量、操作者和原因");
        existingOwner(userId);var row=reservation(userId,requestId);
        String previous=row.getStatus().name();
        if(row.getStatus()==TokenBudgetReservation.Status.RELEASED)
            throw new IllegalStateException("已释放的预占不能再核对");
        if(row.getStatus()==TokenBudgetReservation.Status.SETTLED) {
            if(row.getActualTokens()!=actualTokens)throw new IllegalStateException("已结算，不能再次改变金额");
            return receipt(row);
        }
        Receipt receipt=settle(userId,requestId,actualTokens);
        TokenBudgetAdjustment audit=new TokenBudgetAdjustment();
        audit.setUserId(userId);audit.setRequestId(requestId);audit.setPreviousStatus(previous);
        audit.setActualTokens(actualTokens);audit.setActor(actor);audit.setReason(reason);
        audit.setCreatedAt(LocalDateTime.now(zone));adjustments.save(audit);
        return receipt;
    }

    @Transactional(readOnly=true)
    public List<ReservationView> pending(Long userId) {
        var statuses=List.of(TokenBudgetReservation.Status.RESERVED,TokenBudgetReservation.Status.UNCERTAIN);
        var rows=userId==null?reservations.findTop100ByStatusInOrderByCreatedAtAsc(statuses)
                :reservations.findTop100ByUserIdAndStatusInOrderByCreatedAtAsc(userId,statuses);
        LocalDateTime now=LocalDateTime.now(zone);
        return rows.stream().map(row->new ReservationView(row.getUserId(),row.getRequestId(),
                row.getStatus().name(),row.getReservedTokens(),row.getActualTokens(),row.getUsageDay(),
                row.getCreatedAt(),Math.max(0,Duration.between(row.getCreatedAt(),now).getSeconds()))).toList();
    }

    @Transactional(readOnly=true)
    public List<TokenBudgetAdjustment> audit(Long userId,String requestId) {
        requireRequest(requestId);
        return adjustments.findTop100ByUserIdAndRequestIdOrderByIdDesc(userId,requestId);
    }


    private User owner(Long id) {
        User user=existingOwner(id);
        if(!user.isEnabled())throw new BusinessException(ErrorCode.MEMBER_USER_NOT_FOUND,"用户不存在或已停用");
        return user;
    }
    private User existingOwner(Long id) {
        // Disabling a user prevents new work, but must never prevent already incurred usage settling.
        return users.findByIdForUpdate(id)
                .orElseThrow(()->new BusinessException(ErrorCode.MEMBER_USER_NOT_FOUND,"用户不存在"));
    }
    private long limit(User user) {
        if(user.getDailyTokenLimitOverride()!=null) return Math.max(0,user.getDailyTokenLimitOverride());
        if(user.getMembershipDailyTokenLimit()!=null && (user.getMembershipExpiresAt()==null
                || user.getMembershipExpiresAt().isAfter(LocalDateTime.now(zone))))
            return Math.max(0,user.getMembershipDailyTokenLimit());
        return plans.findByCode(MembershipService.FREE_PLAN_CODE).map(MembershipPlan::getDailyTokenLimit)
                .orElseThrow(()->new IllegalStateException("free membership plan missing"));
    }
    private TokenBudgetDay day(Long userId,LocalDate date) {
        long events=legacyEvents.unreservedTokensBetween(userId,date.atStartOfDay(),date.plusDays(1).atStartOfDay());
        long details=legacyDetails.unreservedTokensBetween(userId,date.atStartOfDay(),date.plusDays(1).atStartOfDay());
        long budgetedDetails=legacyDetails.budgetedTokensBetween(userId,date.atStartOfDay(),date.plusDays(1).atStartOfDay());
        long unreservedAggregate=Math.max(0,legacyDaily.tokensOn(userId,date)-budgetedDetails);
        long legacyTotal=Math.max(events,Math.max(details,unreservedAggregate));
        TokenBudgetDay day=days.findByUserIdAndUsageDay(userId,date).orElseGet(()->{
            long legacy=legacyTotal;
            TokenBudgetDay row=new TokenBudgetDay();row.setUserId(userId);row.setUsageDay(date);
            row.setUsedTokens(legacy);row.setLegacyTokens(legacy);
            return days.save(row);
        });
        // Old clients can deliver their durable outbox after a reservation created today's row.
        // Only unreserved reports participate; new runtime statistics never debit a second time.
        if(legacyTotal>day.getLegacyTokens()) {
            day.setUsedTokens(Math.addExact(day.getUsedTokens(),legacyTotal-day.getLegacyTokens()));
            day.setLegacyTokens(legacyTotal);days.save(day);
        }
        return day;
    }
    private TokenBudgetReservation reservation(Long userId,String id) {
        return reservations.findByUserIdAndRequestId(userId,id)
                .orElseThrow(()->new IllegalArgumentException("reservation not found"));
    }
    private static void requireRequest(String id) {
        if(id==null || id.isBlank() || id.length()>128) throw new IllegalArgumentException("invalid requestId");
    }
    private static Receipt receipt(TokenBudgetReservation row) {
        return new Receipt(row.getRequestId(),row.getStatus().name(),row.getReservedTokens(),row.getActualTokens());
    }
}
