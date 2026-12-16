package uk.gov.justice.laa.ia.datastore.aspect;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.sentry.Sentry;
import io.sentry.metrics.IMetricsApi;
import io.sentry.metrics.MetricsUnit;
import io.sentry.metrics.SentryMetricsParameters;
import java.util.concurrent.TimeUnit;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.Signature;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.data.jpa.repository.support.SimpleJpaRepository;
import uk.gov.justice.laa.ia.datastore.repository.ApplicationRepository;

class DatabaseMetricsAspectTest {

  private final PrometheusMeterRegistry registry =
      new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
  private final DatabaseMetricsAspect sut = new DatabaseMetricsAspect(registry);
  private final ProceedingJoinPoint joinPoint = mock(ProceedingJoinPoint.class);
  private final Signature signature = mock(Signature.class);
  private final IMetricsApi metrics = mock(IMetricsApi.class);

  @Test
  void recordsInheritedSpringDataRepositoryCallsThroughProxy() {
    SimpleJpaRepository<?, ?> repository = mock(SimpleJpaRepository.class);
    when(repository.count()).thenReturn(3L);
    AspectJProxyFactory factory = new AspectJProxyFactory(repository);
    factory.setInterfaces(ApplicationRepository.class);
    factory.addAspect(sut);
    ApplicationRepository proxy = factory.getProxy();

    try (MockedStatic<Sentry> sentry = mockStatic(Sentry.class)) {
      sentry.when(Sentry::metrics).thenReturn(metrics);
      assertThat(proxy.count()).isEqualTo(3L);
    }

    verify(metrics)
        .distribution(
            eq("db.query.duration"),
            org.mockito.ArgumentMatchers.anyDouble(),
            eq(MetricsUnit.Duration.MILLISECOND),
            org.mockito.ArgumentMatchers.any(SentryMetricsParameters.class));
  }

  @Test
  void recordsRepositoryDurationAndReturnsResult() throws Throwable {
    Object result = new Object();
    configureRepositoryCall("findById");
    when(joinPoint.proceed()).thenReturn(result);

    try (MockedStatic<Sentry> sentry = mockStatic(Sentry.class)) {
      sentry.when(Sentry::metrics).thenReturn(metrics);

      assertThat(sut.recordQueryDuration(joinPoint)).isSameAs(result);
    }

    verifyDurationMetric("findById");
    verifyPrometheusMetric("findById");
  }

  @Test
  void recordsRepositoryDurationAndRethrowsFailure() throws Throwable {
    RuntimeException failure = new RuntimeException("repository failed");
    configureRepositoryCall("save");
    when(joinPoint.proceed()).thenThrow(failure);

    try (MockedStatic<Sentry> sentry = mockStatic(Sentry.class)) {
      sentry.when(Sentry::metrics).thenReturn(metrics);

      assertThatThrownBy(() -> sut.recordQueryDuration(joinPoint)).isSameAs(failure);
    }

    verifyDurationMetric("save");
    verifyPrometheusMetric("save");
  }

  private void configureRepositoryCall(String methodName) {
    when(joinPoint.getSignature()).thenReturn(signature);
    when(signature.getDeclaringType()).thenReturn(TestRepository.class);
    when(signature.getName()).thenReturn(methodName);
  }

  private void verifyDurationMetric(String methodName) {
    ArgumentCaptor<Double> duration = ArgumentCaptor.forClass(Double.class);
    ArgumentCaptor<SentryMetricsParameters> parameters =
        ArgumentCaptor.forClass(SentryMetricsParameters.class);

    verify(metrics)
        .distribution(
            eq("db.query.duration"),
            duration.capture(),
            eq(MetricsUnit.Duration.MILLISECOND),
            parameters.capture());

    assertThat(duration.getValue()).isGreaterThanOrEqualTo(0.0);
    assertThat(parameters.getValue().getAttributes().getAttributes())
        .containsKeys("repository", "method");
    assertThat(parameters.getValue().getAttributes().getAttributes().get("repository").getValue())
        .isEqualTo("TestRepository");
    assertThat(parameters.getValue().getAttributes().getAttributes().get("method").getValue())
        .isEqualTo(methodName);
  }

  private void verifyPrometheusMetric(String methodName) {
    Timer timer =
        registry
            .get("db.query.duration")
            .tags("repository", "TestRepository", "method", methodName)
            .timer();
    assertThat(timer.count()).isEqualTo(1);
    assertThat(timer.totalTime(TimeUnit.NANOSECONDS)).isGreaterThanOrEqualTo(0);
    assertThat(registry.scrape())
        .contains("db_query_duration_seconds_count")
        .contains("db_query_duration_seconds_sum")
        .contains("repository=\"TestRepository\"")
        .contains("method=\"" + methodName + "\"");
  }

  private static class TestRepository {}
}
