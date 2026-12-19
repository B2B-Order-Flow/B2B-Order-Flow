package com.b2borderflow.core.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.b2borderflow.core.archive.ExportScheduler;
import com.b2borderflow.core.sla.SlaMonitor;
import com.b2borderflow.core.sla.SlaScheduler;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** Планировщики SLA и экспорта не должны делить один поток. */
class SchedulingConfigTest {

    @Test
    void slaAndExportUseSeparateSchedulers() throws Exception {
        SchedulingConfig config = new SchedulingConfig();
        ThreadPoolTaskScheduler sla = config.slaTaskScheduler();
        ThreadPoolTaskScheduler export = config.exportTaskScheduler();
        sla.afterPropertiesSet();
        export.afterPropertiesSet();
        CountDownLatch exportStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            export.execute(() -> {
                exportStarted.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(exportStarted.await(2, TimeUnit.SECONDS)).isTrue();
            SlaMonitor monitor = mock(SlaMonitor.class);
            sla.submit(new SlaScheduler(monitor)::run).get(2, TimeUnit.SECONDS);
            verify(monitor).processDueTimers();
        } finally {
            release.countDown();
            sla.shutdown();
            export.shutdown();
        }

        assertThat(SlaScheduler.class.getMethod("run").getAnnotation(Scheduled.class).scheduler())
                .isEqualTo("slaTaskScheduler");
        for (String method : new String[]{"process", "cleanup", "recoverStaleRunning"}) {
            assertThat(ExportScheduler.class.getMethod(method).getAnnotation(Scheduled.class).scheduler())
                    .isEqualTo("exportTaskScheduler");
        }
    }
}
