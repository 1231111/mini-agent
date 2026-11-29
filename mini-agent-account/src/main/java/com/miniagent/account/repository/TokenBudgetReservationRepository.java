package com.miniagent.account.repository;
import com.miniagent.account.entity.TokenBudgetReservation;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
public interface TokenBudgetReservationRepository extends JpaRepository<TokenBudgetReservation,Long> {
    Optional<TokenBudgetReservation> findByUserIdAndRequestId(Long userId,String requestId);
    List<TokenBudgetReservation> findTop100ByUserIdAndStatusInOrderByCreatedAtAsc(Long userId,
            Collection<TokenBudgetReservation.Status> statuses);
    List<TokenBudgetReservation> findTop100ByStatusInOrderByCreatedAtAsc(
            Collection<TokenBudgetReservation.Status> statuses);
}
