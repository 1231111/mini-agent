package com.miniagent.account.repository;
import com.miniagent.account.entity.TokenBudgetAdjustment;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
public interface TokenBudgetAdjustmentRepository extends JpaRepository<TokenBudgetAdjustment,Long> {
    List<TokenBudgetAdjustment> findTop100ByUserIdAndRequestIdOrderByIdDesc(Long userId,String requestId);
}
