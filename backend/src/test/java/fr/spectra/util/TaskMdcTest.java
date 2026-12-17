package fr.spectra.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskMdcTest {

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void bindSetsAndClearsCorrelationKeys() {
        assertThat(MDC.get(TaskMdc.KEY_TASK_KIND)).isNull();
        assertThat(MDC.get(TaskMdc.KEY_TASK_ID)).isNull();

        try (TaskMdc.Scope ignored = TaskMdc.bind("ingestion", "task-123")) {
            assertThat(MDC.get(TaskMdc.KEY_TASK_KIND)).isEqualTo("ingestion");
            assertThat(MDC.get(TaskMdc.KEY_TASK_ID)).isEqualTo("task-123");
        }

        assertThat(MDC.get(TaskMdc.KEY_TASK_KIND)).isNull();
        assertThat(MDC.get(TaskMdc.KEY_TASK_ID)).isNull();
    }

    @Test
    void nestedBindRestoresOuterContextEvenOnException() {
        try (TaskMdc.Scope outer = TaskMdc.bind("cleaning", "scan-1")) {
            assertThatThrownBy(() -> {
                try (TaskMdc.Scope inner = TaskMdc.bind("dataset", "ds-2")) {
                    assertThat(MDC.get(TaskMdc.KEY_TASK_KIND)).isEqualTo("dataset");
                    assertThat(MDC.get(TaskMdc.KEY_TASK_ID)).isEqualTo("ds-2");
                    throw new RuntimeException("boom");
                }
            }).isInstanceOf(RuntimeException.class);

            assertThat(MDC.get(TaskMdc.KEY_TASK_KIND)).isEqualTo("cleaning");
            assertThat(MDC.get(TaskMdc.KEY_TASK_ID)).isEqualTo("scan-1");
        }

        assertThat(MDC.get(TaskMdc.KEY_TASK_KIND)).isNull();
        assertThat(MDC.get(TaskMdc.KEY_TASK_ID)).isNull();
    }
}
