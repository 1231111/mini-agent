package com.miniagent.account.web;
import com.miniagent.account.service.TokenBudgetLedgerService;
import com.miniagent.common.ApiResponse;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/membership")
public class TokenBudgetController {
    private final TokenBudgetLedgerService ledger;
    public TokenBudgetController(TokenBudgetLedgerService ledger){this.ledger=ledger;}
    public record Reserve(Long userId,String requestId,long tokens){}
    public record Settle(Long userId,String requestId,long actualTokens){}
    public record Release(Long userId,String requestId,boolean uncertain){}
    public record Override(Long userId,Long dailyTokenLimitOverride){}
    public record Reconcile(Long userId,String requestId,long actualTokens,String actor,String reason){}
    @PostMapping("/token-budget/reserve") public ApiResponse<?> reserve(@RequestBody Reserve body){
        return ApiResponse.ok(ledger.reserve(body.userId(),body.requestId(),body.tokens()));
    }
    @PostMapping("/token-budget/settle") public ApiResponse<?> settle(@RequestBody Settle body){
        return ApiResponse.ok(ledger.settle(body.userId(),body.requestId(),body.actualTokens()));
    }
    @PostMapping("/token-budget/release") public ApiResponse<?> release(@RequestBody Release body){
        return ApiResponse.ok(ledger.release(body.userId(),body.requestId(),body.uncertain()));
    }
    @PostMapping("/admin/user-quota") public ApiResponse<?> override(@RequestBody Override body){
        ledger.updateOverride(body.userId(),body.dailyTokenLimitOverride());return ApiResponse.ok(null);
    }
    @PostMapping("/admin/token-budget/reconcile") public ApiResponse<?> reconcile(@RequestBody Reconcile body){
        return ApiResponse.ok(ledger.reconcile(body.userId(),body.requestId(),body.actualTokens(),body.actor(),body.reason()));
    }
    @GetMapping("/admin/token-budget/pending") public ApiResponse<?> pending(@RequestParam(required=false) Long userId){
        return ApiResponse.ok(ledger.pending(userId));
    }
    @GetMapping("/admin/token-budget/audit") public ApiResponse<?> audit(@RequestParam Long userId,@RequestParam String requestId){
        return ApiResponse.ok(ledger.audit(userId,requestId));
    }
}
