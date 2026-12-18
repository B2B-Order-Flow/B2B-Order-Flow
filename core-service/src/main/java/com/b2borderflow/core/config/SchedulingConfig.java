package com.b2borderflow.core.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Планировщики ядра разделены по назначению: длинная выгрузка CSV/PDF не должна
 * занимать поток, который обрабатывает предупреждения и просрочки SLA.
 */
@Configuration
public class SchedulingConfig {

    @Bean(name = "slaTaskScheduler")
    public ThreadPoolTaskScheduler slaTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("sla-scheduler-");
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        return scheduler;
    }

    @Bean(name = "exportTaskScheduler")
    public ThreadPoolTaskScheduler exportTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("export-scheduler-");
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        return scheduler;
    }
}
