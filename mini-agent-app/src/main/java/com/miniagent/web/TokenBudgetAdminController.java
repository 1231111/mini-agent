package com.miniagent.web;
import com.miniagent.common.ApiResponse;
import com.miniagent.config.cloud.CloudMembershipClient;
import com.miniagent.config.security.CurrentUser;
import org.springframework.web.bind.annotation.*;
/** Covered by the system-admin SecurityFilterChain matcher. */
@RestController @RequestMapping("/api/admin/users/{userId}/token-budget")
public class TokenBudgetAdminController {
    private final CloudMembershipClient account;
    private final CurrentUser current;
    public TokenBudgetAdminController(CloudMembershipClient account,CurrentUser current){this.account=account;this.current=current;}
    public record Reconcile(long actualTokens,String reason){}
    @PostMapping("/{requestId}/reconcile") public ApiResponse<?> reconcile(@PathVariable Long userId,
            @PathVariable String requestId,@RequestBody Reconcile body){
        return ApiResponse.ok(account.reconcileBudget(userId,requestId,body.actualTokens(),
                "agent-admin:"+current.userId(),body.reason()));
    }
    @GetMapping
    public ApiResponse<?> pending(@PathVariable Long userId){
        return ApiResponse.ok(account.pendingBudgetReservations(userId));
    }
    @GetMapping("/{requestId}/audit")
    public ApiResponse<?> audit(@PathVariable Long userId,@PathVariable String requestId){
        return ApiResponse.ok(account.budgetAudit(userId,requestId));
    }
}
