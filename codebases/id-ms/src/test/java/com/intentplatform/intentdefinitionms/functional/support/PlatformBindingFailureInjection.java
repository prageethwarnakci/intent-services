package com.intentplatform.intentdefinitionms.functional.support;

import static org.junit.jupiter.api.Assertions.fail;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Failure injection for the service token binding check (OpenSpec change {@code
 * id-ms-group-authorization-phase-4-peer-and-platform}, task 2.4). The one thing asked of the
 * production code is the public interface {@code security.ServiceTokenBinding}, implemented by one
 * Spring bean that the group check receives by that interface type and calls, inside its error
 * guard, for a platform entry. Its methods are the developer's choice: while armed, every call of
 * every method throws.
 */
public final class PlatformBindingFailureInjection {

  private static final String SEAM =
      "com.intentplatform.intentdefinitionms.security.ServiceTokenBinding";

  private static final AtomicBoolean ARMED = new AtomicBoolean();
  private static final AtomicInteger REACHED = new AtomicInteger();

  /** The exception injected; no production code knows it. */
  public static final class InjectedFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;

    InjectedFailure() {
      super("injected failure in the binding check");
    }
  }

  private PlatformBindingFailureInjection() {}

  /** Makes the binding check throw until {@link #disarm()}. */
  public static void arm() {
    requireSeam();
    ARMED.set(true);
  }

  public static void disarm() {
    ARMED.set(false);
    REACHED.set(0);
  }

  /** How many calls reached the binding check since the last {@link #disarm()}. */
  public static int reached() {
    return REACHED.get();
  }

  /** Fails the test, naming the type that must be created, when the seam does not exist. */
  public static void requireSeam() {
    if (seamClass() == null) {
      fail(
          "The production seam "
              + SEAM
              + " does not exist yet: it must be a public interface with one Spring bean that the"
              + " group check receives by that type and calls for a platform entry.");
    }
  }

  private static Class<?> seamClass() {
    try {
      return Class.forName(SEAM);
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private interface Wrapped {}

  private static final class Injector implements BeanPostProcessor {

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
      Class<?> seam = seamClass();
      if (bean instanceof Wrapped || seam == null || !seam.isInstance(bean)) {
        return bean;
      }
      return Proxy.newProxyInstance(
          seam.getClassLoader(),
          new Class<?>[] {seam, Wrapped.class},
          (proxy, method, args) -> {
            if (method.getDeclaringClass() != Object.class) {
              REACHED.incrementAndGet();
              if (ARMED.get()) {
                throw new InjectedFailure();
              }
            }
            try {
              return method.invoke(bean, args);
            } catch (InvocationTargetException e) {
              throw e.getCause();
            }
          });
    }
  }

  /** Import this into a {@code @SpringBootTest} to be able to arm the failure. */
  @TestConfiguration(proxyBeanMethods = false)
  public static class Config {

    @Bean
    static BeanPostProcessor platformBindingFailureInjector() {
      return new Injector();
    }
  }
}
