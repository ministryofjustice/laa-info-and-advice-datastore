package uk.gov.justice.laa.ia.datastore.aspect;

import io.micrometer.core.instrument.MeterRegistry;
import io.sentry.Sentry;
import io.sentry.SentryAttribute;
import io.sentry.SentryAttributes;
import io.sentry.metrics.MetricsUnit;
import io.sentry.metrics.SentryMetricsParameters;
import java.util.concurrent.TimeUnit;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

/** Records the duration of every Spring Data repository call in Sentry and Prometheus. */
@Aspect
@Component
public class DatabaseMetricsAspect {

  private static final String METRIC_NAME = "db.query.duration";

  private final MeterRegistry meterRegistry;

  public DatabaseMetricsAspect(MeterRegistry meterRegistry) {
    this.meterRegistry = meterRegistry;
  }

  /** Records elapsed repository-call time while preserving the result or exception. */
  @Around("this(org.springframework.data.repository.Repository)")
  public Object recordQueryDuration(ProceedingJoinPoint joinPoint) throws Throwable {
    long start = System.nanoTime();
    try {
      return joinPoint.proceed();
    } finally {
      long durationNanos = System.nanoTime() - start;
      String repository = joinPoint.getSignature().getDeclaringType().getSimpleName();
      String method = joinPoint.getSignature().getName();
      meterRegistry
          .timer(METRIC_NAME, "repository", repository, "method", method)
          .record(durationNanos, TimeUnit.NANOSECONDS);
      Sentry.metrics()
          .distribution(
              METRIC_NAME,
              durationNanos / 1_000_000.0,
              MetricsUnit.Duration.MILLISECOND,
              SentryMetricsParameters.create(
                  SentryAttributes.of(
                      SentryAttribute.stringAttribute("repository", repository),
                      SentryAttribute.stringAttribute("method", method))));
    }
  }
}
