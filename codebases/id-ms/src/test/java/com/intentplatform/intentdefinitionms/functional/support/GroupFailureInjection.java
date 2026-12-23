package com.intentplatform.intentdefinitionms.functional.support;

import static org.junit.jupiter.api.Assertions.fail;

import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.EnumMap;
import java.util.Enumeration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Failure injection for the group check (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, tasks 2.6, 2.7 and 2.15), with no production code
 * made for the test beyond three plain interfaces. Import {@link Config} into a
 * {@code @SpringBootTest}; arm one {@link Stage} at a time with {@link #arm(Stage)} and disarm in
 * an {@code @AfterEach} with {@link #disarm()}.
 *
 * <p>The stages and where the failure is raised:
 *
 * <ul>
 *   <li>{@link Stage#HEADER}: a request wrapper installed ahead of the security chain throws when
 *       the group header is read ({@code getHeader} or {@code getHeaders} of {@code x-group-id}).
 *       Needs no production type.
 *   <li>{@link Stage#POLICY_LOOKUP}, {@link Stage#ROLE_RESOLUTION} and {@link
 *       Stage#AUTHORITY_REPLACEMENT}: the Spring bean that implements the interface named in {@link
 *       Stage#seamType()} is wrapped by a proxy that throws on every call while armed and otherwise
 *       delegates. The production filter must receive that bean by its interface type.
 *   <li>{@link Stage#AUDIT_WRITE}: the {@code IdMsAuditRepository} bean is wrapped so that every
 *       {@code save*}, {@code delete*} and {@code flush*} call throws a data access exception while
 *       armed: the audit store rejects the write. The audit write must go through that repository.
 * </ul>
 *
 * <p>The wrapped doubles count the calls that reach them while armed or not, so a test can prove
 * that the injection point is on the request path: a test that arms a stage and then sees the
 * request succeed would otherwise pass for the wrong reason.
 */
public final class GroupFailureInjection {

  private static final String SECURITY = "com.intentplatform.intentdefinitionms.security.";

  /** Where a failure is injected. */
  public enum Stage {
    HEADER(null),
    POLICY_LOOKUP(SECURITY + "GroupEntryLookup"),
    ROLE_RESOLUTION(SECURITY + "GroupRoleResolver"),
    AUTHORITY_REPLACEMENT(SECURITY + "GroupAuthorityReplacer"),
    AUDIT_WRITE(null),
    /**
     * The binding decisions of batch 3: the create check, the row check, the list filter and the
     * {@code observe} evaluation. Every call the service layer makes to decide a binding goes
     * through the one Spring bean that implements this public interface, so a test can make it
     * throw. The interface does not exist until the developer creates it (the report of the batch 3
     * RED names the expectation).
     */
    BINDING(SECURITY + "GroupBinding");

    private final String seamType;

    Stage(String seamType) {
      this.seamType = seamType;
    }

    /** The interface of the production seam, or {@code null} when the stage has none. */
    public String seamType() {
      return seamType;
    }
  }

  /** The exception injected; no production code knows it. */
  public static final class InjectedFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;

    InjectedFailure(Stage stage) {
      super("injected failure at " + stage);
    }
  }

  private static final Map<Stage, AtomicBoolean> ARMED = new EnumMap<>(Stage.class);
  private static final Map<Stage, AtomicInteger> REACHED = new EnumMap<>(Stage.class);

  static {
    for (Stage stage : Stage.values()) {
      ARMED.put(stage, new AtomicBoolean());
      REACHED.put(stage, new AtomicInteger());
    }
  }

  private GroupFailureInjection() {}

  /** Makes the production seam of {@code stage} throw until {@link #disarm()}. */
  public static void arm(Stage stage) {
    requireSeam(stage);
    ARMED.get(stage).set(true);
  }

  /** Disarms every stage and clears the call counts. */
  public static void disarm() {
    for (Stage stage : Stage.values()) {
      ARMED.get(stage).set(false);
      REACHED.get(stage).set(0);
    }
  }

  /** How many calls reached the double of {@code stage} since the last {@link #disarm()}. */
  public static int reached(Stage stage) {
    return REACHED.get(stage).get();
  }

  /** Fails the test, naming the type that must be created, when the seam does not exist. */
  public static void requireSeam(Stage stage) {
    if (stage.seamType() != null && seamClass(stage) == null) {
      String receiver =
          stage == Stage.BINDING
              ? "the service layer calls for every binding decision (the create check, the row"
                  + " check, the list filter and the observe evaluation)"
              : "the group-context filter receives";
      fail(
          "The production seam "
              + stage.seamType()
              + " does not exist yet: it must be created as a public interface, with"
              + " one Spring bean implementing it that "
              + receiver
              + " by that interface type (tasks 2.6 and 2.7 of the change).");
    }
  }

  private static Class<?> seamClass(Stage stage) {
    try {
      return Class.forName(stage.seamType());
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  /** A marker on every proxy this class makes, so a bean is never wrapped twice. */
  private interface Wrapped {}

  /** Wraps the seam beans and the audit repository; register it with {@link Config}. */
  private static final class Injector implements BeanPostProcessor {

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
      if (bean instanceof Wrapped) {
        return bean;
      }
      for (Stage stage : Stage.values()) {
        if (stage == Stage.AUDIT_WRITE) {
          if (bean instanceof IdMsAuditRepository) {
            return wrap(bean, IdMsAuditRepository.class, stage);
          }
        } else if (stage.seamType() != null) {
          Class<?> seam = seamClass(stage);
          if (seam != null && seam.isInstance(bean)) {
            return wrap(bean, seam, stage);
          }
        }
      }
      return bean;
    }

    private static Object wrap(Object target, Class<?> type, Stage stage) {
      return Proxy.newProxyInstance(
          type.getClassLoader(),
          new Class<?>[] {type, Wrapped.class},
          (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
              return invoke(target, method, args);
            }
            if (stage == Stage.AUDIT_WRITE) {
              if (isWrite(method)) {
                REACHED.get(stage).incrementAndGet();
                if (ARMED.get(stage).get()) {
                  throw new DataAccessResourceFailureException("injected audit store failure");
                }
              }
            } else {
              REACHED.get(stage).incrementAndGet();
              if (ARMED.get(stage).get()) {
                throw new InjectedFailure(stage);
              }
            }
            return invoke(target, method, args);
          });
    }

    private static boolean isWrite(Method method) {
      String name = method.getName();
      return name.startsWith("save") || name.startsWith("delete") || name.startsWith("flush");
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
      try {
        return method.invoke(target, args);
      } catch (InvocationTargetException e) {
        throw e.getCause();
      }
    }
  }

  /** Reading the group header fails while {@link Stage#HEADER} is armed. */
  private static final class HeaderFailureFilter extends OncePerRequestFilter implements Ordered {

    @Override
    public int getOrder() {
      // After the correlation filter (highest precedence), ahead of the security chain.
      return Ordered.HIGHEST_PRECEDENCE + 10;
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
        throws ServletException, IOException {
      filterChain.doFilter(new FailingHeaderRequest(request), response);
    }
  }

  private static final class FailingHeaderRequest extends HttpServletRequestWrapper {

    FailingHeaderRequest(HttpServletRequest request) {
      super(request);
    }

    @Override
    public String getHeader(String name) {
      failIfGroupHeader(name);
      return super.getHeader(name);
    }

    @Override
    public Enumeration<String> getHeaders(String name) {
      failIfGroupHeader(name);
      return super.getHeaders(name);
    }

    private static void failIfGroupHeader(String name) {
      if (GroupFunctionalTestBase.GROUP_HEADER.equalsIgnoreCase(name)) {
        REACHED.get(Stage.HEADER).incrementAndGet();
        if (ARMED.get(Stage.HEADER).get()) {
          throw new InjectedFailure(Stage.HEADER);
        }
      }
    }
  }

  /** Import this into a {@code @SpringBootTest} to be able to arm the stages. */
  @TestConfiguration(proxyBeanMethods = false)
  public static class Config {

    @Bean
    static BeanPostProcessor groupFailureInjector() {
      return new Injector();
    }

    @Bean
    OncePerRequestFilter groupHeaderFailureFilter() {
      return new HeaderFailureFilter();
    }
  }
}
