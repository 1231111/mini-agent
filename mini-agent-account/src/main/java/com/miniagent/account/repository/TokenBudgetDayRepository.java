package com.miniagent.account.repository;
import com.miniagent.account.entity.TokenBudgetDay;
import org.springframework.data.jpa.repository.JpaRepository;
import java.time.LocalDate;
import java.util.Optional;
public interface TokenBudgetDayRepository extends JpaRepository<TokenBudgetDay,Long> {
    Optional<TokenBudgetDay> findByUserIdAndUsageDay(Long userId, LocalDate usageDay);
}
