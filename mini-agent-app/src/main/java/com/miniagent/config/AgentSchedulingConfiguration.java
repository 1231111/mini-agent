package com.miniagent.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** Slow scans must not occupy the goal-claim heartbeat scheduler. */
@Configuration(proxyBeanMethods = false)
public class AgentSchedulingConfiguration {
    @Bean(name = "taskScheduler")
    public ThreadPoolTaskScheduler taskScheduler() { return scheduler(4, "agent-maintenance-"); }

    @Bean(name = "goalLeaseScheduler")
    public ThreadPoolTaskScheduler goalLeaseScheduler() { return scheduler(2, "goal-lease-"); }

    private static ThreadPoolTaskScheduler scheduler(int size, String name) {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(size);
        scheduler.setThreadNamePrefix(name);
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        return scheduler;
    }
}
