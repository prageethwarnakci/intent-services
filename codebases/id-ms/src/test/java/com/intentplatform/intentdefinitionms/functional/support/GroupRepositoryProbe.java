package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.MDC;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * A recording and failing double in front of the specification record repository (OpenSpec change
 * {@code id-ms-group-authorization-phase-2-observe}, tasks 2.6, 2.7, 2.9 and 2.12), with no
 * production type made for the test. Import {@link Config} into a {@code @SpringBootTest}.
 *
 * <p>Every call to the repository on a request thread is recorded under the correlation identifier
 * of the request (the identifier a test chose with {@code Request.correlation}), so a test can ask
 * which reads and which locking reads one request made, and in which order. A locking read is a
 * method whose name ends with {@code ForUpdate}; every other method is a plain read or a write.
 *
 * <p>Three failures can be armed for one correlation identifier at a time:
 *
 * <ul>
 *   <li>{@link #failPlainReadBeforeLocks}: a plain (not locking) call made before the request has
 *       made any locking call throws {@link InjectedFailure}. Today's write routes take their locks
 *       first, so this reaches only a plain read that the group binding adds ahead of the locks.
 *   <li>{@link #failKeyReads}: a call whose name starts with {@code findSpecKeys} throws {@link
 *       InjectedFailure}, wherever it falls in the request, before or after a lock. It is the seam
 *       for the plain read of the keys of an id when a test must not depend on that read's place.
 *   <li>{@link #failCounts}: a call whose name starts with {@code count} throws {@link
 *       InjectedFailure}: the extra count of a list under {@code observe}.
 * </ul>
 *
 * <p>A failing call is recorded before it throws, so it is the last entry of {@link #calls} when
 * nothing else reaches the repository after it. The probe sees only this repository: a statement of
 * another repository or of a template (the audit insert) is not recorded, and an injected failure
 * is a Java exception thrown before the call reaches the database, so it does not abort a database
 * transaction the way a failed PostgreSQL statement does.
 *
 * <p>{@link #afterKeyRead} runs an action of the test once, right after the request's plain read of
 * the keys of an id returns and before the request takes its locks: the moment at which another
 * transaction can add a row to the id.
 */
public final class GroupRepositoryProbe {

  /** The exception injected; no production code knows it. */
  public static final class InjectedFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;

    InjectedFailure(String method) {
      super("injected repository failure in " + method);
    }
  }

  private static final Map<String, List<String>> CALLS = new ConcurrentHashMap<>();
  private static final Set<String> PLAIN_READ_FAILS = ConcurrentHashMap.newKeySet();
  private static final Set<String> KEY_READ_FAILS = ConcurrentHashMap.newKeySet();
  private static final Set<String> COUNT_FAILS = ConcurrentHashMap.newKeySet();
  private static final Map<String, Runnable> AFTER_KEY_READ = new ConcurrentHashMap<>();

  private GroupRepositoryProbe() {}

  /** Forgets every recorded call and disarms every failure and action. */
  public static void reset() {
    CALLS.clear();
    PLAIN_READ_FAILS.clear();
    KEY_READ_FAILS.clear();
    COUNT_FAILS.clear();
    AFTER_KEY_READ.clear();
  }

  /** The names of the repository methods the request made, in order. */
  public static List<String> calls(String correlationId) {
    List<String> calls = CALLS.get(correlationId);
    if (calls == null) {
      return List.of();
    }
    synchronized (calls) {
      return List.copyOf(calls);
    }
  }

  /** The locking calls of the request (names ending with {@code ForUpdate}), in order. */
  public static List<String> lockingCalls(String correlationId) {
    return calls(correlationId).stream().filter(GroupRepositoryProbe::isLocking).toList();
  }

  /** The calls of the request that take no lock, in order. */
  public static List<String> plainCalls(String correlationId) {
    return calls(correlationId).stream().filter(name -> !isLocking(name)).toList();
  }

  /** Arms {@link InjectedFailure} for a plain call made before the request's first lock. */
  public static void failPlainReadBeforeLocks(String correlationId) {
    PLAIN_READ_FAILS.add(correlationId);
  }

  /**
   * Arms {@link InjectedFailure} for a {@code findSpecKeys*} call of the request, wherever it is.
   */
  public static void failKeyReads(String correlationId) {
    KEY_READ_FAILS.add(correlationId);
  }

  /** Arms {@link InjectedFailure} for a {@code count*} call of the request. */
  public static void failCounts(String correlationId) {
    COUNT_FAILS.add(correlationId);
  }

  /**
   * Runs {@code action} once on the request thread, right after the request's first plain read of
   * the keys of an id ({@code findSpecKeys*}) returns and before its next call.
   */
  public static void afterKeyRead(String correlationId, Runnable action) {
    AFTER_KEY_READ.put(correlationId, action);
  }

  private static boolean isLocking(String methodName) {
    return methodName.endsWith("ForUpdate");
  }

  /** A marker on the proxy, so a bean is never wrapped twice. */
  private interface Wrapped {}

  private static final class Probe implements BeanPostProcessor {

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
      if (bean instanceof Wrapped || !(bean instanceof IntentSpecificationRecordRepository)) {
        return bean;
      }
      return Proxy.newProxyInstance(
          IntentSpecificationRecordRepository.class.getClassLoader(),
          new Class<?>[] {IntentSpecificationRecordRepository.class, Wrapped.class},
          (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
              return invoke(bean, method, args);
            }
            String correlationId = MDC.get("correlationId");
            if (correlationId != null) {
              record(correlationId, method);
            }
            Object result = invoke(bean, method, args);
            if (correlationId != null && method.getName().startsWith("findSpecKeys")) {
              Runnable action = AFTER_KEY_READ.remove(correlationId);
              if (action != null) {
                action.run();
              }
            }
            return result;
          });
    }

    private static void record(String correlationId, Method method) {
      List<String> calls =
          CALLS.computeIfAbsent(
              correlationId, id -> Collections.synchronizedList(new ArrayList<>()));
      String name = method.getName();
      boolean lockedBefore;
      synchronized (calls) {
        lockedBefore = calls.stream().anyMatch(GroupRepositoryProbe::isLocking);
        calls.add(name);
      }
      if (COUNT_FAILS.contains(correlationId) && name.startsWith("count")) {
        throw new InjectedFailure(name);
      }
      if (KEY_READ_FAILS.contains(correlationId) && name.startsWith("findSpecKeys")) {
        throw new InjectedFailure(name);
      }
      if (PLAIN_READ_FAILS.contains(correlationId) && !isLocking(name) && !lockedBefore) {
        throw new InjectedFailure(name);
      }
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
      try {
        return method.invoke(target, args);
      } catch (InvocationTargetException e) {
        throw e.getCause();
      }
    }
  }

  /** Import this into a {@code @SpringBootTest} to record and to be able to arm the failures. */
  @TestConfiguration(proxyBeanMethods = false)
  public static class Config {

    @Bean
    static BeanPostProcessor groupRepositoryProbe() {
      return new Probe();
    }
  }
}
