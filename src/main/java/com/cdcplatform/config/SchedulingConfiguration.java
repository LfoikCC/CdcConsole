package com.cdcplatform.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 定时任务的线程隔离。
 *
 * <p>Spring 默认调度池只有 1 个线程，而这里有 22 个 {@code @Scheduled}（含 100ms 的采集轮询、
 * 250ms 的投递触发）。一旦某个 tick 变慢，采集和投递会一起停摆——这是当前架构最脆弱的单点。
 *
 * <p>这里显式声明两个调度器，不依赖 Spring Boot 自动配置的创建条件：
 * <ul>
 *   <li>{@code taskScheduler}：主池，大小由 {@code spring.task.scheduling.pool.size} 控制，承载绝大多数任务；</li>
 *   <li>{@code probeScheduler}：只有 1 个线程，专门跑会在调度线程里对源库做网络 IO 的巡检，
 *       慢了只影响自己，不牵连采集与投递。</li>
 * </ul>
 */
@Configuration
public class SchedulingConfiguration {

    /** 主调度池：固定任务都落在这里。 */
    @Bean
    public ThreadPoolTaskScheduler taskScheduler(
            @Value("${spring.task.scheduling.pool.size:16}") int poolSize) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(Math.max(4, poolSize));
        scheduler.setThreadNamePrefix("cdc-sched-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(20);
        return scheduler;
    }

    /** 源库巡检专用：串行执行，与主调度池隔离。 */
    @Bean
    public ThreadPoolTaskScheduler probeScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("cdc-probe-");
        // 关停时等当前这轮探测结束，避免半途断开源库连接留下悬空会话
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(15);
        return scheduler;
    }
}
